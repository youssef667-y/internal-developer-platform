package com.example.minipaas.reconciler;

import com.example.minipaas.domain.Deployment;
import com.example.minipaas.domain.DeploymentRepository;
import com.example.minipaas.domain.DeploymentStatus;
import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.RevisionRepository;
import com.example.minipaas.domain.Service;
import com.example.minipaas.domain.ServiceRepository;
import com.example.minipaas.domain.ServiceStatus;
import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.ObservedState;
import com.example.minipaas.provider.RoutingRef;
import com.example.minipaas.provider.ServiceSpec;
import com.example.minipaas.provider.TaskDefinitionRef;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Converges services toward their desired state through a {@link ComputeProvider}.
 *
 * <p>Each service is reconciled in three steps, so that no database transaction stays open
 * while the provider talks to AWS:
 * <ol>
 *   <li><b>Claim</b> (short transaction): take a lease by writing {@code locked_until} and a
 *       random {@code lease_token}. The lease is committed before any work starts, so other
 *       reconcilers skip the service, and the lease of a crashed reconciler simply expires.</li>
 *   <li><b>Work</b> (no transaction): idempotent provider calls.</li>
 *   <li><b>Record</b> (short transaction): release the lease only if the token still matches,
 *       then write the outcome. A reconciler whose lease was taken over discards its result.
 *       After a failure the lease is replaced by an exponential backoff.</li>
 * </ol>
 */
@org.springframework.stereotype.Service
public class ReconcilerEngine {

	private static final Logger log = LoggerFactory.getLogger(ReconcilerEngine.class);

	private static final Duration LEASE_DURATION = Duration.ofSeconds(30);
	private static final Backoff BACKOFF = new Backoff(Duration.ofSeconds(5), Duration.ofMinutes(5));
	private static final int MAX_SERVICES_PER_PASS = 100;
	private static final int MAX_RECORD_ATTEMPTS = 3;
	private static final List<DeploymentStatus> ACTIVE_DEPLOYMENT_STATUSES =
			List.of(DeploymentStatus.PENDING, DeploymentStatus.FAILED, DeploymentStatus.IN_PROGRESS);

	private final ServiceRepository serviceRepository;
	private final RevisionRepository revisionRepository;
	private final DeploymentRepository deploymentRepository;
	private final ComputeProvider computeProvider;
	private final TransactionTemplate transactions;
	private final Clock clock;

	@Autowired
	public ReconcilerEngine(
			ServiceRepository serviceRepository,
			RevisionRepository revisionRepository,
			DeploymentRepository deploymentRepository,
			ComputeProvider computeProvider,
			PlatformTransactionManager transactionManager) {
		this(serviceRepository, revisionRepository, deploymentRepository, computeProvider,
				transactionManager, Clock.systemUTC());
	}

	ReconcilerEngine(
			ServiceRepository serviceRepository,
			RevisionRepository revisionRepository,
			DeploymentRepository deploymentRepository,
			ComputeProvider computeProvider,
			PlatformTransactionManager transactionManager,
			Clock clock) {
		this.serviceRepository = serviceRepository;
		this.revisionRepository = revisionRepository;
		this.deploymentRepository = deploymentRepository;
		this.computeProvider = computeProvider;
		this.transactions = new TransactionTemplate(transactionManager);
		this.clock = clock;
	}

	/**
	 * Reconciles services whose desired state changed. Each service is attempted at most once,
	 * so a service that keeps failing cannot stall the pass.
	 *
	 * @return the number of services reconciled
	 */
	public int reconcilePending() {
		return reconcileEach(serviceRepository.findIdsNeedingReconcile(
				clock.instant(), Limit.of(MAX_SERVICES_PER_PASS)));
	}

	/**
	 * Periodic full resync: reconciles every live service, which also corrects drift.
	 */
	@Scheduled(cron = "${reconciler.schedule.cron:0 * * * * *}", zone = "${reconciler.schedule.zone:UTC}")
	public void reconcileScheduled() {
		reconcileEach(serviceRepository.findIdsDueForResync(clock.instant(), Limit.of(MAX_SERVICES_PER_PASS)));
	}

	/**
	 * Reconciles one service if its lease can be taken.
	 *
	 * @return false when the service is deleted, leased by another reconciler, or backing off
	 */
	public boolean reconcile(UUID serviceId) {
		UUID leaseToken = transactions.execute(status -> claim(serviceId));
		if (leaseToken == null) {
			return false;
		}

		Work work = null;
		RoutingRef routing = null;
		RuntimeException failure = null;
		try {
			work = transactions.execute(status -> prepare(serviceId));
			routing = converge(work);
		} catch (RuntimeException exception) {
			failure = exception;
		}

		recordWithRetry(serviceId, leaseToken, work, routing, failure);
		return true;
	}

	private int reconcileEach(List<UUID> serviceIds) {
		int reconciled = 0;
		for (UUID serviceId : serviceIds) {
			try {
				if (reconcile(serviceId)) {
					reconciled++;
				}
			} catch (RuntimeException exception) {
				// Only database errors reach this point; provider errors are recorded per service.
				log.error("Reconciler could not process service {}", serviceId, exception);
			}
		}
		return reconciled;
	}

	private UUID claim(UUID serviceId) {
		Instant now = clock.instant();
		UUID leaseToken = UUID.randomUUID();
		int claimed = serviceRepository.claimLease(serviceId, leaseToken, now, now.plus(LEASE_DURATION));
		return claimed == 1 ? leaseToken : null;
	}

	private Work prepare(UUID serviceId) {
		Service service = serviceRepository.findById(serviceId)
				.orElseThrow(() -> new IllegalStateException("Claimed service no longer exists"));
		Revision revision = desiredRevision(service);
		ServiceSpec spec = toSpec(service, revision);
		if (service.getStatus() == ServiceStatus.DELETING) {
			return new Work(service.getGeneration(), true, spec, revision, service.getReplicas(), null);
		}

		Deployment deployment = activeDeployment(service, revision);
		if (deployment != null) {
			deployment.start();
		}
		return new Work(service.getGeneration(), false, spec, revision, service.getReplicas(),
				deployment == null ? null : deployment.getId());
	}

	/**
	 * @return the service's routing, or null for a teardown
	 */
	private RoutingRef converge(Work work) {
		if (work.teardown()) {
			computeProvider.deleteService(work.spec());
			return null;
		}

		TaskDefinitionRef taskDefinition = computeProvider.ensureTaskDefinition(work.spec(), work.revision());
		RoutingRef routing = computeProvider.ensureRouting(work.spec());
		computeProvider.ensureService(work.spec(), taskDefinition, routing, work.replicas());
		ObservedState observed = computeProvider.observe(work.spec());
		if (!observed.deploymentComplete()) {
			throw new IllegalStateException("Provider did not report a healthy deployment");
		}
		return routing;
	}

	/**
	 * Records the outcome. A conflicting API write rolls the attempt back; the next attempt
	 * re-reads the service, so the API's newer desired state is kept.
	 */
	private void recordWithRetry(
			UUID serviceId, UUID leaseToken, Work work, RoutingRef routing, RuntimeException failure) {
		for (int attempt = 1; attempt <= MAX_RECORD_ATTEMPTS; attempt++) {
			try {
				transactions.executeWithoutResult(status -> {
					record(serviceId, leaseToken, work, routing, failure);
					// Flush inside the callback so a version conflict surfaces here, translated.
					serviceRepository.flush();
				});
				return;
			} catch (OptimisticLockingFailureException conflict) {
				log.debug("Service {} changed while its result was recorded (attempt {})", serviceId, attempt);
			}
		}
		log.warn("Could not record the reconcile result for service {}; it is retried when the lease expires",
				serviceId);
	}

	private void record(UUID serviceId, UUID leaseToken, Work work, RoutingRef routing, RuntimeException failure) {
		if (!releaseLease(serviceId, leaseToken, failure != null)) {
			log.warn("Lease on service {} was taken over by another reconciler; discarding this result", serviceId);
			return;
		}

		Service service = serviceRepository.findById(serviceId)
				.orElseThrow(() -> new IllegalStateException("Reconciled service no longer exists"));
		Deployment deployment = work == null || work.deploymentId() == null
				? null
				: deploymentRepository.findById(work.deploymentId()).orElse(null);

		if (failure == null) {
			if (work.teardown()) {
				service.markDeleted();
			} else {
				service.markObserved(work.generation());
				service.recordUrl(routing.url());
				if (deployment != null) {
					deployment.succeed();
				}
			}
			return;
		}

		String error = errorMessage(failure);
		log.warn("Reconciling service {} failed: {}", serviceId, error);
		service.markDegraded();
		if (deployment != null) {
			deployment.fail(error);
		}
	}

	private boolean releaseLease(UUID serviceId, UUID leaseToken, boolean failed) {
		if (!failed) {
			return serviceRepository.releaseLease(serviceId, leaseToken) == 1;
		}
		int attempt = serviceRepository.findReconcileAttempts(serviceId) + 1;
		Instant retryAt = clock.instant().plus(BACKOFF.delayFor(attempt));
		return serviceRepository.releaseLeaseWithBackoff(serviceId, leaseToken, retryAt) == 1;
	}

	private Deployment activeDeployment(Service service, Revision revision) {
		return deploymentRepository
				.findByServiceIdAndRevisionIdAndStatusInOrderByStartedAtDesc(
						service.getId(), revision.getId(), ACTIVE_DEPLOYMENT_STATUSES)
				.stream()
				.findFirst()
				.orElse(null);
	}

	private Revision desiredRevision(Service service) {
		UUID revisionId = service.getDesiredRevisionId();
		if (revisionId == null) {
			throw new IllegalStateException("Service has no desired revision");
		}
		return revisionRepository.findById(revisionId)
				.filter(revision -> revision.getService().getId().equals(service.getId()))
				.orElseThrow(() -> new IllegalStateException("Desired revision was not found"));
	}

	private ServiceSpec toSpec(Service service, Revision revision) {
		return new ServiceSpec(
				service.getId(),
				service.getTenantId(),
				service.getName(),
				revision.getPort(),
				revision.getHealthCheckPath());
	}

	private String errorMessage(RuntimeException failure) {
		String message = failure.getMessage();
		return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
	}

	/**
	 * What one reconcile has to do, read in the prepare transaction. {@code generation} is the
	 * generation being converged; the API may advance the service past it while work runs.
	 */
	private record Work(
			long generation,
			boolean teardown,
			ServiceSpec spec,
			Revision revision,
			int replicas,
			UUID deploymentId) {
	}
}
