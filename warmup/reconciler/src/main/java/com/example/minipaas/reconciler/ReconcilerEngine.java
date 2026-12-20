package com.example.minipaas.reconciler;

import com.example.minipaas.domain.Addon;
import com.example.minipaas.domain.AddonRepository;
import com.example.minipaas.domain.AddonStatus;
import com.example.minipaas.domain.AuditEvent;
import com.example.minipaas.domain.AuditEventRepository;
import com.example.minipaas.domain.Deployment;
import com.example.minipaas.domain.DeploymentRepository;
import com.example.minipaas.domain.DeploymentStatus;
import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.RevisionRepository;
import com.example.minipaas.domain.Service;
import com.example.minipaas.domain.ServiceRepository;
import com.example.minipaas.domain.ServiceStatus;
import com.example.minipaas.provider.AddonBinding;
import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.ObservedState;
import com.example.minipaas.provider.ObservedState.Rollout;
import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.RoutingRef;
import com.example.minipaas.provider.ServiceSpec;
import com.example.minipaas.provider.TaskDefinitionRef;
import com.example.minipaas.provider.secrets.SecretStore;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Limit;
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
 *       then write the outcome. A reconciler whose lease was taken over discards its result.</li>
 * </ol>
 *
 * <p>The service's latest deployment decides what the work is (see {@link Mode}). A rollout is
 * pushed to the provider once, then only watched: a deployment that failed, for example because
 * the ECS circuit breaker rolled it back, is never pushed again. The previous revision keeps
 * serving, and a newer deploy is the way forward.
 *
 * <p>Provider errors are retried with exponential backoff. Waiting for a rollout or a teardown
 * is not an error: the service is simply looked at again a few seconds later.
 *
 * <p>A revision that needs add-ons (ADR 0021) is wired to them through the {@link ServiceSpec}.
 * Until every one of them is available, the service waits without any provider call.
 */
@org.springframework.stereotype.Service
public class ReconcilerEngine {

	private static final Logger log = LoggerFactory.getLogger(ReconcilerEngine.class);

	/**
	 * How long a claim or renewal keeps other reconcilers away. The lease is renewed before every
	 * step that changes the provider, so it only has to outlast one step: a few provider calls,
	 * each bounded by the provider's own call timeout (15 seconds for AWS).
	 */
	static final Duration LEASE_DURATION = Duration.ofSeconds(60);
	private static final Backoff BACKOFF = new Backoff(Duration.ofSeconds(5), Duration.ofMinutes(5));
	static final Duration CHECK_AGAIN_AFTER = Duration.ofSeconds(10);
	private static final int MAX_SERVICES_PER_PASS = 100;
	private static final int MAX_RECORD_ATTEMPTS = 3;

	/**
	 * What one reconcile does, chosen from the service's latest deployment.
	 */
	enum Mode {
		/** The latest deployment is PENDING: push its revision, then watch it. */
		DEPLOY,
		/** The latest deployment is IN_PROGRESS: watch the rollout without pushing again. */
		WATCH,
		/** The latest deployment SUCCEEDED: make sure its revision still runs (drift correction). */
		RESYNC,
		/** The latest deployment FAILED: keep the last successful revision running. */
		KEEP_PREVIOUS,
		/** The latest deployment FAILED and none ever succeeded: only observe. */
		OBSERVE_ONLY,
		/** The service is DELETING: tear it down. */
		TEARDOWN,
		/** The revision needs an add-on that is not ready (or is gone): no provider call. */
		WAIT_FOR_ADDONS
	}

	private final ServiceRepository serviceRepository;
	private final AddonRepository addonRepository;
	private final RevisionRepository revisionRepository;
	private final DeploymentRepository deploymentRepository;
	private final ComputeProvider computeProvider;
	private final SecretStore secretStore;
	private final ServiceDashboards dashboards;
	private final AuditEventRepository auditEvents;
	private final TransactionTemplate transactions;
	private final Clock clock;
	private final MeterRegistry meters;

	@Autowired
	public ReconcilerEngine(
			ServiceRepository serviceRepository,
			AddonRepository addonRepository,
			RevisionRepository revisionRepository,
			DeploymentRepository deploymentRepository,
			ComputeProvider computeProvider,
			SecretStore secretStore,
			ServiceDashboards dashboards,
			AuditEventRepository auditEvents,
			PlatformTransactionManager transactionManager,
			MeterRegistry meters) {
		this(serviceRepository, addonRepository, revisionRepository, deploymentRepository, computeProvider, secretStore,
				dashboards, auditEvents, transactionManager, Clock.systemUTC(), meters);
	}

	ReconcilerEngine(
			ServiceRepository serviceRepository,
			AddonRepository addonRepository,
			RevisionRepository revisionRepository,
			DeploymentRepository deploymentRepository,
			ComputeProvider computeProvider,
			SecretStore secretStore,
			ServiceDashboards dashboards,
			AuditEventRepository auditEvents,
			PlatformTransactionManager transactionManager,
			Clock clock,
			MeterRegistry meters) {
		this.serviceRepository = serviceRepository;
		this.addonRepository = addonRepository;
		this.revisionRepository = revisionRepository;
		this.deploymentRepository = deploymentRepository;
		this.computeProvider = computeProvider;
		this.secretStore = secretStore;
		this.dashboards = dashboards;
		this.auditEvents = auditEvents;
		this.transactions = new TransactionTemplate(transactionManager);
		this.clock = clock;
		this.meters = meters;
	}

	/**
	 * Reconciles services whose desired state changed or whose rollout is under way. Each service
	 * is attempted at most once, so a service that keeps failing cannot stall the pass.
	 *
	 * @return the number of services reconciled
	 */
	public int reconcilePending() {
		return timePass("pending", () -> reconcileEach(serviceRepository.findIdsNeedingReconcile(
				clock.instant(), Limit.of(MAX_SERVICES_PER_PASS))));
	}

	/**
	 * Full resync: reconciles every live service, which also corrects drift.
	 *
	 * @return the number of services reconciled
	 */
	public int resyncAll() {
		return timePass("resync", () -> reconcileEach(
				serviceRepository.findIdsDueForResync(clock.instant(), Limit.of(MAX_SERVICES_PER_PASS))));
	}

	/**
	 * Times a pass of a loop and counts the services it reconciled. A loop that stops passing shows
	 * as a flat {@code reconciler_pass_seconds_count}, which the "reconciler stalled" alert watches.
	 */
	private int timePass(String loop, Supplier<Integer> pass) {
		Integer reconciled = Timer.builder("reconciler.pass")
				.description("One pass of a reconciler loop")
				.tag("loop", loop)
				.register(meters)
				.record(pass);
		meters.counter("reconciler.services.reconciled", "loop", loop).increment(reconciled);
		return reconciled;
	}

	/**
	 * Reconciles one service if its lease can be taken.
	 *
	 * @return false when the service is deleted, leased by another reconciler, or waiting
	 */
	public boolean reconcile(UUID serviceId) {
		UUID leaseToken = transactions.execute(status -> claim(serviceId));
		if (leaseToken == null) {
			return false;
		}
		log.debug("Claimed service {} with lease {}", serviceId, leaseToken);

		Lease lease = new Lease(serviceId, leaseToken);
		Work work = null;
		Outcome outcome = null;
		RuntimeException failure = null;
		long started = System.nanoTime();
		try {
			work = transactions.execute(status -> prepare(serviceId));
			outcome = converge(work, lease);
		} catch (LeaseLostException lost) {
			// Another reconciler owns the service now; leave everything to it.
			logLostLease(serviceId);
			timeReconcile(work, "lease_lost", started);
			return true;
		} catch (RuntimeException exception) {
			failure = exception;
		}

		timeReconcile(work, failure == null ? "success" : "failure", started);
		recordWithRetry(serviceId, leaseToken, work, outcome, failure);
		log.debug("Released service {} with lease {} ({})", serviceId, leaseToken,
				work == null ? "failed before work" : work.mode());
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
		if (service.getStatus() == ServiceStatus.DELETING) {
			// Nothing is wired for a teardown, so its add-ons do not matter.
			Revision revision = revision(service, service.getDesiredRevisionId());
			return new Work(Mode.TEARDOWN, service.getGeneration(), toSpec(service, revision, List.of()), revision,
					service.getReplicas(), null, null, false);
		}

		Deployment latest = deploymentRepository.findFirstByServiceIdOrderByCreatedAtDesc(serviceId).orElse(null);
		if (latest == null) {
			// Services created before deployments were tracked.
			Revision revision = revision(service, service.getDesiredRevisionId());
			return withAddons(Mode.RESYNC, service, revision, null);
		}

		Mode mode;
		UUID revisionId = latest.getRevisionId();
		switch (latest.getStatus()) {
			case PENDING -> mode = Mode.DEPLOY;
			case IN_PROGRESS -> mode = Mode.WATCH;
			case SUCCEEDED -> mode = Mode.RESYNC;
			default -> {
				Deployment lastGood = deploymentRepository
						.findFirstByServiceIdAndStatusOrderByCreatedAtDesc(serviceId, DeploymentStatus.SUCCEEDED)
						.orElse(null);
				mode = lastGood == null ? Mode.OBSERVE_ONLY : Mode.KEEP_PREVIOUS;
				revisionId = lastGood == null ? revisionId : lastGood.getRevisionId();
			}
		}
		return withAddons(mode, service, revision(service, revisionId), latest.getId());
	}

	/**
	 * The work for {@code mode}, with the revision's add-ons resolved to what the provider wires
	 * in. If one of them is not ready, the service waits instead: nothing that depends on a
	 * database moves until the database is available. A deploy that needs a deleted add-on fails.
	 */
	private Work withAddons(Mode mode, Service service, Revision revision, UUID deploymentId) {
		Map<String, UUID> needed = new TreeMap<>(revision.getAddons());
		Map<UUID, Addon> addons = needed.isEmpty() ? Map.of()
				: addonRepository.findByIdIn(needed.values()).stream()
						.collect(Collectors.toMap(Addon::getId, Function.identity()));
		List<AddonBinding> bindings = new ArrayList<>();
		String blockedBy = null;
		boolean dependencyGone = false;
		for (Map.Entry<String, UUID> need : needed.entrySet()) {
			Addon addon = addons.get(need.getValue());
			if (addon == null || addon.isDeletingOrDeleted()) {
				blockedBy = "Add-on " + (addon == null ? need.getValue() : addon.getName()) + " needed as "
						+ need.getKey() + " is deleted";
				dependencyGone = true;
				break;
			}
			boolean ready = addon.isWirable() && (mode != Mode.DEPLOY || addon.getStatus() == AddonStatus.AVAILABLE);
			if (!ready) {
				blockedBy = "Waiting for add-on " + addon.getName() + " (" + addon.getStatus() + ")";
				break;
			}
			bindings.add(new AddonBinding(need.getKey(), addon.getConnectionSecretRef(), addon.getClientSecurityGroupRef()));
		}
		Mode effective = blockedBy == null ? mode : Mode.WAIT_FOR_ADDONS;
		return new Work(effective, service.getGeneration(), toSpec(service, revision, bindings), revision,
				service.getReplicas(), deploymentId, blockedBy, dependencyGone && mode == Mode.DEPLOY);
	}

	/**
	 * Drives the provider towards the work's target. Before each step that changes something the
	 * lease is renewed; if it was lost meanwhile, for example because a slow provider call outlived
	 * it, the pass stops there. A stale reconciler therefore cannot, say, recreate a service that
	 * its successor has just torn down.
	 */
	private Outcome converge(Work work, Lease lease) {
		if (work.mode() == Mode.WAIT_FOR_ADDONS) {
			return new Outcome(null, null, false);
		}
		if (work.mode() == Mode.TEARDOWN) {
			renew(lease);
			boolean computeGone = computeProvider.deleteService(work.spec());
			if (computeGone) {
				// Secrets last: no task is left that could still need them.
				renew(lease);
				secretStore.deleteAll(work.spec().tenantId(), work.spec().serviceId());
				dashboards.delete(work.spec());
			}
			return new Outcome(null, null, computeGone);
		}

		renew(lease);
		TaskDefinitionRef taskDefinition = computeProvider.ensureTaskDefinition(work.spec(), work.revision());
		renew(lease);
		RoutingRef routing = computeProvider.ensureRouting(work.spec());
		ObservedState observed;
		switch (work.mode()) {
			case WATCH -> {
				observed = computeProvider.observe(work.spec(), taskDefinition);
				if (!observed.exists()) {
					// Deleted by hand mid-rollout: put it back.
					renew(lease);
					computeProvider.ensureService(work.spec(), taskDefinition, routing, work.replicas());
					observed = computeProvider.observe(work.spec(), taskDefinition);
				}
			}
			case OBSERVE_ONLY -> observed = computeProvider.observe(work.spec(), taskDefinition);
			default -> {
				renew(lease);
				computeProvider.ensureService(work.spec(), taskDefinition, routing, work.replicas());
				observed = computeProvider.observe(work.spec(), taskDefinition);
				if (work.mode() == Mode.DEPLOY) {
					// Once per new generation, not on every pass: Grafana is not asked every minute.
					dashboards.ensure(work.spec());
				}
			}
		}
		return new Outcome(observed, routing, false);
	}

	private void renew(Lease lease) {
		Instant expiresAt = clock.instant().plus(LEASE_DURATION);
		Integer renewed = transactions.execute(
				status -> serviceRepository.renewLease(lease.serviceId(), lease.token(), expiresAt));
		if (renewed == null || renewed != 1) {
			throw new LeaseLostException();
		}
	}

	/**
	 * Records the outcome. A conflicting API write rolls the attempt back; the next attempt
	 * re-reads the service, so the API's newer desired state is kept.
	 */
	private void recordWithRetry(
			UUID serviceId, UUID leaseToken, Work work, Outcome outcome, RuntimeException failure) {
		for (int attempt = 1; attempt <= MAX_RECORD_ATTEMPTS; attempt++) {
			try {
				transactions.executeWithoutResult(status -> {
					record(serviceId, leaseToken, work, outcome, failure);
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

	private void record(UUID serviceId, UUID leaseToken, Work work, Outcome outcome, RuntimeException failure) {
		if (failure != null) {
			if (!releaseWithBackoff(serviceId, leaseToken)) {
				logLostLease(serviceId);
				return;
			}
			recordFailure(serviceId, work, failure);
			return;
		}

		boolean released = checkAgain(work, outcome)
				? serviceRepository.releaseLeaseUntil(serviceId, leaseToken, clock.instant().plus(CHECK_AGAIN_AFTER)) == 1
				: serviceRepository.releaseLease(serviceId, leaseToken) == 1;
		if (!released) {
			logLostLease(serviceId);
			return;
		}

		Service service = serviceRepository.findById(serviceId)
				.orElseThrow(() -> new IllegalStateException("Reconciled service no longer exists"));
		Deployment deployment = work.deploymentId() == null
				? null
				: deploymentRepository.findById(work.deploymentId()).filter(Deployment::isActive).orElse(null);
		apply(service, deployment, work, outcome);
	}

	/**
	 * Whether AWS is still working on the service (a rollout or a teardown), so that it should be
	 * looked at again shortly instead of at the next resync.
	 */
	static boolean checkAgain(Work work, Outcome outcome) {
		if (work.mode() == Mode.WAIT_FOR_ADDONS) {
			return !work.dependencyGone();
		}
		if (work.mode() == Mode.TEARDOWN) {
			return !outcome.teardownComplete();
		}
		Rollout rollout = outcome.observed().rollout();
		return switch (work.mode()) {
			case DEPLOY, RESYNC -> rollout == Rollout.IN_PROGRESS || rollout == Rollout.ABSENT
					|| rollout == Rollout.OTHER_REVISION;
			case WATCH -> rollout == Rollout.IN_PROGRESS || rollout == Rollout.ABSENT;
			default -> false;
		};
	}

	/**
	 * Applies a successful reconcile to the service and its deployment.
	 */
	private void apply(Service service, Deployment deployment, Work work, Outcome outcome) {
		if (work.mode() == Mode.WAIT_FOR_ADDONS) {
			if (work.dependencyGone()) {
				fail(service, deployment, work, work.blockedBy());
			}
			return;
		}
		if (work.mode() == Mode.TEARDOWN) {
			if (outcome.teardownComplete()) {
				service.markDeleted();
				audit(service, "service.deleted", Map.of());
				log.info("Service {} deleted", service.getId());
			}
			return;
		}

		ObservedState observed = outcome.observed();
		service.recordRunningReplicas(observed.runningReplicas());
		Rollout rollout = observed.rollout();
		switch (work.mode()) {
			case DEPLOY, WATCH -> {
				if (rollout == Rollout.COMPLETED) {
					succeed(service, deployment, work, outcome);
				} else if (rollout == Rollout.FAILED
						|| (rollout == Rollout.OTHER_REVISION && work.mode() == Mode.WATCH)) {
					// OTHER_REVISION while watching: ECS replaced our rollout, i.e. rolled it back.
					String error = rollout == Rollout.FAILED
							? "Rollout failed: " + describe(observed.message())
							: "Rollout was rolled back: " + describe(observed.message());
					fail(service, deployment, work, error);
				} else {
					if (deployment != null) {
						deployment.start();
					}
					service.markDeploying();
				}
			}
			case RESYNC -> {
				if (rollout == Rollout.COMPLETED) {
					service.markObserved(work.generation());
					service.recordUrl(outcome.routing().url());
				} else if (rollout == Rollout.FAILED) {
					service.markDegraded("Restoring revision " + work.revision().getNumber() + " failed: "
							+ describe(observed.message()));
				} else {
					// Drift correction started a rollout, for example after the service was deleted by hand.
					if (service.getStatus() != ServiceStatus.DEPLOYING) {
						audit(service, "service.drift_corrected", Map.of("revision", work.revision().getNumber(),
								"found", observed.rollout().name()));
					}
					service.markDeploying();
				}
			}
			case KEEP_PREVIOUS -> {
				if (rollout == Rollout.COMPLETED) {
					service.recordUrl(outcome.routing().url());
				}
			}
			default -> {
				// OBSERVE_ONLY: nothing to change.
			}
		}
	}

	/** An audit entry for what the reconciler concluded, in the transaction that records it. */
	private void audit(Service service, String action, Map<String, ?> details) {
		auditEvents.save(new AuditEvent(clock.instant(), service.getTenantId(), AuditEvent.RECONCILER, action,
				service.getId(), details));
	}

	private void timeReconcile(Work work, String result, long startedNanos) {
		Timer.builder("reconciler.reconcile")
				.description("Reconciling one service: read, converge with the provider")
				.tag("mode", work == null ? "unknown" : work.mode().name().toLowerCase(Locale.ROOT))
				.tag("result", result)
				.register(meters)
				.record(Duration.ofNanos(System.nanoTime() - startedNanos));
	}

	/**
	 * Counts a finished deployment and how long it took from the request to the outcome.
	 */
	private void countDeployment(Deployment deployment, String result) {
		String kind = deployment.getKind().name().toLowerCase(Locale.ROOT);
		meters.counter("deployments.finished", "kind", kind, "result", result).increment();
		if (deployment.getCreatedAt() != null) {
			Timer.builder("deployments.duration")
					.description("From the deploy request to the deployment's outcome")
					.tag("kind", kind)
					.tag("result", result)
					.register(meters)
					.record(Duration.between(deployment.getCreatedAt(), clock.instant()));
		}
	}

	/**
	 * Whether a provider error is AWS throttling, which the AWS error alert treats apart.
	 */
	public static boolean isThrottling(String message) {
		return message != null && (message.contains("Throttl") || message.contains("TooManyRequests")
				|| message.contains("RequestLimitExceeded") || message.contains("Rate exceeded"));
	}

	private void succeed(Service service, Deployment deployment, Work work, Outcome outcome) {
		if (deployment != null) {
			deployment.succeed();
			countDeployment(deployment, "succeeded");
			audit(service, "deployment.succeeded", Map.of("deployment", deployment.getId(),
					"kind", deployment.getKind().name(), "revision", work.revision().getNumber()));
			log.info("Deployment {} of service {} succeeded (revision {})",
					deployment.getId(), service.getId(), work.revision().getNumber());
		}
		service.markObserved(work.generation());
		service.recordUrl(outcome.routing().url());
	}

	private void fail(Service service, Deployment deployment, Work work, String error) {
		if (deployment != null) {
			deployment.fail(error);
			countDeployment(deployment, "failed");
			audit(service, "deployment.failed", Map.of("deployment", deployment.getId(),
					"kind", deployment.getKind().name(), "revision", work.revision().getNumber(),
					"error", error.length() > 500 ? error.substring(0, 500) : error));
			log.warn("Deployment {} of service {} failed (revision {}): {}",
					deployment.getId(), service.getId(), work.revision().getNumber(), error);
		}
		service.markDeploymentFailed(work.generation(), error);
	}

	private void recordFailure(UUID serviceId, Work work, RuntimeException failure) {
		Service service = serviceRepository.findById(serviceId)
				.orElseThrow(() -> new IllegalStateException("Reconciled service no longer exists"));
		String error = errorMessage(failure);
		log.warn("Reconciling service {} failed: {}", serviceId, error);
		if (failure instanceof ProviderFailure providerFailure) {
			meters.counter("provider.failures",
					"operation", providerFailure.operation() == null ? "unknown" : providerFailure.operation().name(),
					"throttled", String.valueOf(isThrottling(failure.getMessage()))).increment();
		} else {
			meters.counter("reconciler.errors", "exception", failure.getClass().getSimpleName()).increment();
		}
		service.markDegraded(error);
		if (work != null && work.deploymentId() != null) {
			// Provider errors are retried, so the deployment stays under way and keeps the error.
			deploymentRepository.findById(work.deploymentId()).ifPresent(deployment -> deployment.recordError(error));
		}
	}

	private boolean releaseWithBackoff(UUID serviceId, UUID leaseToken) {
		int attempt = serviceRepository.findReconcileAttempts(serviceId) + 1;
		Instant retryAt = clock.instant().plus(BACKOFF.delayFor(attempt));
		return serviceRepository.releaseLeaseWithBackoff(serviceId, leaseToken, retryAt) == 1;
	}

	private void logLostLease(UUID serviceId) {
		log.warn("Lease on service {} was taken over by another reconciler; discarding this result", serviceId);
	}

	private Revision revision(Service service, UUID revisionId) {
		if (revisionId == null) {
			throw new IllegalStateException("Service has no desired revision");
		}
		return revisionRepository.findById(revisionId)
				.filter(revision -> revision.getService().getId().equals(service.getId()))
				.orElseThrow(() -> new IllegalStateException("Revision " + revisionId + " was not found"));
	}

	private ServiceSpec toSpec(Service service, Revision revision, List<AddonBinding> addons) {
		return new ServiceSpec(
				service.getId(),
				service.getTenantId(),
				service.getName(),
				revision.getPort(),
				revision.getHealthCheckPath(),
				addons);
	}

	private static String describe(String message) {
		return message == null || message.isBlank() ? "no reason given" : message;
	}

	private String errorMessage(RuntimeException failure) {
		String message = failure.getMessage();
		return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
	}

	/**
	 * What one reconcile has to do, read in the prepare transaction. {@code generation} is the
	 * generation being converged; the API may advance the service past it while work runs.
	 * {@code blockedBy} says why a {@link Mode#WAIT_FOR_ADDONS} waits; {@code dependencyGone}
	 * means it never will, and the deployment fails.
	 */
	record Work(
			Mode mode,
			long generation,
			ServiceSpec spec,
			Revision revision,
			int replicas,
			UUID deploymentId,
			String blockedBy,
			boolean dependencyGone) {
	}

	/**
	 * What the provider reported: the observed state and routing, or for a teardown whether
	 * everything is gone.
	 */
	record Outcome(ObservedState observed, RoutingRef routing, boolean teardownComplete) {
	}

	private record Lease(UUID serviceId, UUID token) {
	}

	/** The lease expired while work was under way and another reconciler has taken it. */
	private static final class LeaseLostException extends RuntimeException {

		LeaseLostException() {
			super(null, null, false, false);
		}
	}
}
