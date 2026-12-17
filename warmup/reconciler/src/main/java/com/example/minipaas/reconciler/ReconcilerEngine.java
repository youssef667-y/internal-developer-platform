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
import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.RoutingRef;
import com.example.minipaas.provider.ServiceSpec;
import com.example.minipaas.provider.TaskDefinitionRef;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;

/**
 * Claims one stale service at a time and converges its desired state through a provider.
 */
@org.springframework.stereotype.Service
public class ReconcilerEngine {

	private static final Duration LEASE_DURATION = Duration.ofSeconds(30);
	private static final List<DeploymentStatus> ACTIVE_DEPLOYMENT_STATUSES =
			List.of(DeploymentStatus.PENDING, DeploymentStatus.FAILED, DeploymentStatus.IN_PROGRESS);

	private final ServiceRepository serviceRepository;
	private final RevisionRepository revisionRepository;
	private final DeploymentRepository deploymentRepository;
	private final ComputeProvider computeProvider;
	private final Clock clock;

	@Autowired
	public ReconcilerEngine(
			ServiceRepository serviceRepository,
			RevisionRepository revisionRepository,
			DeploymentRepository deploymentRepository,
			ComputeProvider computeProvider) {
		this(serviceRepository, revisionRepository, deploymentRepository, computeProvider, Clock.systemUTC());
	}

	ReconcilerEngine(
			ServiceRepository serviceRepository,
			RevisionRepository revisionRepository,
			DeploymentRepository deploymentRepository,
			ComputeProvider computeProvider,
			Clock clock) {
		this.serviceRepository = serviceRepository;
		this.revisionRepository = revisionRepository;
		this.deploymentRepository = deploymentRepository;
		this.computeProvider = computeProvider;
		this.clock = clock;
	}

	/**
	 * Reconciles one eligible service. A false result means no work was available.
	 */
	@Transactional
	public boolean reconcileOnce() {
		return reconcileOnce(false);
	}

	private boolean reconcileOnce(boolean includeDrift) {
		Instant now = clock.instant();
		Instant lockedUntil = now.plus(LEASE_DURATION);
		if (serviceRepository.claimNext(now, lockedUntil, includeDrift) == 0) {
			return false;
		}

		Service service = serviceRepository.findFirstByLockedUntilOrderByUpdatedAtAsc(lockedUntil);
		if (service == null) {
			throw new IllegalStateException("A service was claimed but could not be loaded");
		}

		try {
			reconcile(service);
		} catch (ProviderFailure | IllegalArgumentException | IllegalStateException failure) {
			recordFailure(service, failure);
		} finally {
			serviceRepository.releaseLock(service.getId());
		}
		return true;
	}

	/**
	 * Drains currently eligible work until no service can be claimed.
	 */
	@Transactional
	public int reconcileAll() {
		int reconciled = 0;
		while (reconcileOnce(false)) {
			reconciled++;
		}
		return reconciled;
	}

	@Scheduled(cron = "${reconciler.schedule.cron:0 * * * * *}", zone = "${reconciler.schedule.zone:UTC}")
	@Transactional
	public void reconcileScheduled() {
		int candidates = (int) Math.min(serviceRepository.countEligible(clock.instant()), Integer.MAX_VALUE);
		for (int i = 0; i < candidates; i++) {
			if (!reconcileOnce(true)) {
				return;
			}
		}
	}

	private void reconcile(Service service) {
		if (service.getStatus() == ServiceStatus.DELETING) {
			Revision revision = desiredRevision(service);
			computeProvider.deleteService(toSpec(service, revision));
			service.markDeleted();
			serviceRepository.save(service);
			return;
		}

		Revision revision = desiredRevision(service);
		ServiceSpec spec = toSpec(service, revision);
		Deployment deployment = activeDeployment(service, revision);
		if (deployment != null) {
			deployment.start();
			deploymentRepository.save(deployment);
		}

		TaskDefinitionRef taskDefinition = computeProvider.ensureTaskDefinition(spec, revision);
		RoutingRef routing = computeProvider.ensureRouting(spec);
		computeProvider.ensureService(spec, taskDefinition, routing, service.getReplicas());
		ObservedState observed = computeProvider.observe(spec);

		if (!observed.deploymentComplete()) {
			throw new IllegalStateException("Provider did not report a healthy deployment");
		}
		if (deployment != null) {
			deployment.succeed();
			deploymentRepository.save(deployment);
		}
		service.markObserved();
		serviceRepository.save(service);
	}

	private void recordFailure(Service service, RuntimeException failure) {
		Revision revision = desiredRevision(service);
		Deployment deployment = activeDeployment(service, revision);
		if (deployment != null) {
			deployment.fail(errorMessage(failure));
			deploymentRepository.save(deployment);
		}
		service.markDegraded();
		serviceRepository.save(service);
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
}
