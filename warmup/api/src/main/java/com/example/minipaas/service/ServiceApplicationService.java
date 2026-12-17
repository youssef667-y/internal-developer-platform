package com.example.minipaas.service;

import com.example.minipaas.domain.Deployment;
import com.example.minipaas.domain.DeploymentKind;
import com.example.minipaas.domain.DeploymentRepository;
import com.example.minipaas.domain.DeploymentStatus;
import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.RevisionRepository;
import com.example.minipaas.domain.Service;
import com.example.minipaas.domain.ServiceRepository;
import com.example.minipaas.provider.ecs.FargateTaskSize;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.annotation.Transactional;

/**
 * The API's use cases. Every write only changes desired state in Postgres and returns; the
 * reconciler does the work in AWS.
 */
@org.springframework.stereotype.Service
public class ServiceApplicationService {

	private static final UUID DEV_TENANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
	private static final List<DeploymentStatus> ACTIVE_DEPLOYMENT_STATUSES =
			List.of(DeploymentStatus.PENDING, DeploymentStatus.IN_PROGRESS);
	private final ServiceRepository serviceRepository;
	private final RevisionRepository revisionRepository;
	private final DeploymentRepository deploymentRepository;

	public ServiceApplicationService(
			ServiceRepository serviceRepository,
			RevisionRepository revisionRepository,
			DeploymentRepository deploymentRepository) {
		this.serviceRepository = serviceRepository;
		this.revisionRepository = revisionRepository;
		this.deploymentRepository = deploymentRepository;
	}

	@Transactional
	public ServiceResponse create(CreateServiceRequest request) {
		if (serviceRepository.existsByTenantIdAndName(DEV_TENANT_ID, request.name())) {
			throw new DuplicateServiceException(request.name());
		}
		FargateTaskSize.validate(request.cpu(), request.memory());

		Service service = new Service(DEV_TENANT_ID, request.name(), request.replicas());
		serviceRepository.saveAndFlush(service);
		Revision revision = new Revision(
				service,
				1,
				request.image(),
				request.cpu(),
				request.memory(),
				request.port(),
				request.healthCheckPath(),
				request.env());
		revisionRepository.saveAndFlush(revision);
		service.setDesiredRevision(revision.getId());
		serviceRepository.saveAndFlush(service);
		deploymentRepository.save(new Deployment(service.getId(), revision.getId(), DeploymentKind.CREATE));
		return toResponse(service);
	}

	@Transactional(readOnly = true)
	public Page<ServiceResponse> list(Pageable pageable) {
		return serviceRepository.findByTenantId(DEV_TENANT_ID, pageable).map(this::toResponse);
	}

	@Transactional(readOnly = true)
	public ServiceResponse get(UUID id) {
		return toResponse(findService(id));
	}

	/**
	 * Deploys a new revision built from the request, or an existing revision of the service when
	 * {@code revisionId} is given.
	 */
	@Transactional
	public DeploymentResponse deploy(UUID serviceId, DeployServiceRequest request) {
		Service service = findLiveService(serviceId);
		Revision revision;

		if (request.revisionId() != null) {
			revision = findRevision(serviceId, request.revisionId());
		} else {
			validateNewRevision(request);
			FargateTaskSize.validate(request.cpu(), request.memory());
			int nextNumber = revisionRepository.findHighestNumber(serviceId) + 1;
			revision = new Revision(
					service,
					nextNumber,
					request.image(),
					request.cpu(),
					request.memory(),
					request.port(),
					request.healthCheckPath(),
					request.env());
			revisionRepository.saveAndFlush(revision);
		}

		int replicas = request.replicas() == null ? service.getReplicas() : request.replicas();
		return startDeployment(service, revision, replicas, DeploymentKind.DEPLOY);
	}

	/**
	 * Deploys an earlier revision again. Revisions are immutable, so this is an ordinary
	 * deployment of an old revision; the reconciler needs nothing special for it.
	 *
	 * <p>Without a revision, the target is the revision of the most recent successful deployment
	 * other than the desired revision: after a failed deploy, the revision still serving; after a
	 * successful one, the revision before it. Rolling back twice in a row therefore undoes the
	 * first rollback, as on Heroku.
	 */
	@Transactional
	public DeploymentResponse rollback(UUID serviceId, RollbackRequest request) {
		Service service = findLiveService(serviceId);
		RollbackRequest rollback = request == null ? RollbackRequest.PREVIOUS : request;
		UUID desiredRevisionId = service.getDesiredRevisionId();
		Revision target;

		if (rollback.revisionId() != null) {
			target = findRevision(serviceId, rollback.revisionId());
			if (target.getId().equals(desiredRevisionId) && !latestDeploymentFailed(serviceId)) {
				throw new RollbackNotPossibleException(
						"Revision " + target.getNumber() + " is already the service's desired revision");
			}
		} else {
			Deployment previous = deploymentRepository
					.findFirstByServiceIdAndStatusAndRevisionIdNotOrderByCreatedAtDesc(
							serviceId, DeploymentStatus.SUCCEEDED, desiredRevisionId)
					.orElseThrow(() -> new RollbackNotPossibleException(
							"No earlier revision of the service was ever deployed successfully"));
			target = findRevision(serviceId, previous.getRevisionId());
		}

		return startDeployment(service, target, service.getReplicas(), DeploymentKind.ROLLBACK);
	}

	@Transactional(readOnly = true)
	public Page<DeploymentResponse> deployments(UUID serviceId, Pageable pageable) {
		findService(serviceId);
		Page<Deployment> deployments = deploymentRepository.findByServiceIdOrderByCreatedAtDesc(serviceId, pageable);
		Map<UUID, Integer> numbers = revisionNumbers(deployments.map(Deployment::getRevisionId).toList());
		return deployments.map(deployment ->
				DeploymentResponse.from(deployment, numbers.get(deployment.getRevisionId())));
	}

	@Transactional(readOnly = true)
	public Page<RevisionResponse> revisions(UUID serviceId, Pageable pageable) {
		Service service = findService(serviceId);
		UUID liveRevisionId = liveRevisionId(serviceId);
		return revisionRepository.findByServiceId(serviceId, pageable)
				.map(revision -> RevisionResponse.from(revision, service.getDesiredRevisionId(), liveRevisionId));
	}

	@Transactional(readOnly = true)
	public RevisionResponse revision(UUID serviceId, UUID revisionId) {
		Service service = findService(serviceId);
		return RevisionResponse.from(
				findRevision(serviceId, revisionId), service.getDesiredRevisionId(), liveRevisionId(serviceId));
	}

	@Transactional
	public ServiceResponse delete(UUID serviceId) {
		Service service = findService(serviceId);
		service.markDeleting();
		serviceRepository.save(service);
		return toResponse(service);
	}

	/**
	 * Points the service at {@code revision} and records a pending deployment for it. Only the
	 * latest deployment is rolled out; earlier ones still under way end here as superseded.
	 */
	private DeploymentResponse startDeployment(Service service, Revision revision, int replicas, DeploymentKind kind) {
		service.requestDeployment(revision.getId(), replicas);
		serviceRepository.saveAndFlush(service);
		Deployment deployment = new Deployment(service.getId(), revision.getId(), kind);
		deploymentRepository.findByServiceIdAndStatusIn(service.getId(), ACTIVE_DEPLOYMENT_STATUSES)
				.forEach(active -> active.supersede(deployment.getId()));
		return DeploymentResponse.from(deploymentRepository.save(deployment), revision.getNumber());
	}

	private boolean latestDeploymentFailed(UUID serviceId) {
		return deploymentRepository.findFirstByServiceIdOrderByCreatedAtDesc(serviceId)
				.map(latest -> latest.getStatus() == DeploymentStatus.FAILED)
				.orElse(false);
	}

	private UUID liveRevisionId(UUID serviceId) {
		return deploymentRepository
				.findFirstByServiceIdAndStatusOrderByCreatedAtDesc(serviceId, DeploymentStatus.SUCCEEDED)
				.map(Deployment::getRevisionId)
				.orElse(null);
	}

	private Map<UUID, Integer> revisionNumbers(Collection<UUID> revisionIds) {
		return revisionRepository.findAllById(revisionIds.stream().distinct().toList()).stream()
				.collect(Collectors.toMap(Revision::getId, Revision::getNumber));
	}

	private ServiceResponse toResponse(Service service) {
		Deployment latest = deploymentRepository.findFirstByServiceIdOrderByCreatedAtDesc(service.getId()).orElse(null);
		UUID latestRevisionId = latest == null ? null : latest.getRevisionId();
		UUID liveRevisionId = liveRevisionId(service.getId());
		Map<UUID, Integer> numbers = revisionNumbers(
				Stream.of(service.getDesiredRevisionId(), liveRevisionId, latestRevisionId)
						.filter(Objects::nonNull)
						.toList());
		return ServiceResponse.from(
				service,
				numberOf(numbers, service.getDesiredRevisionId()),
				numberOf(numbers, liveRevisionId),
				ServiceConditions.of(service, latest, numberOf(numbers, latestRevisionId)));
	}

	private static Integer numberOf(Map<UUID, Integer> numbers, UUID revisionId) {
		return revisionId == null ? null : numbers.get(revisionId);
	}

	private Service findService(UUID serviceId) {
		return serviceRepository.findById(serviceId)
				.filter(service -> service.getTenantId().equals(DEV_TENANT_ID))
				.orElseThrow(() -> new ServiceNotFoundException(serviceId));
	}

	/**
	 * A service that can still change: not deleted and not being deleted.
	 */
	private Service findLiveService(UUID serviceId) {
		Service service = findService(serviceId);
		if (service.isDeletingOrDeleted()) {
			throw new ServiceDeletingException(serviceId);
		}
		return service;
	}

	/**
	 * A revision of the service. A revision of another service is reported as not found, so that
	 * its existence is not revealed.
	 */
	private Revision findRevision(UUID serviceId, UUID revisionId) {
		return revisionRepository.findByIdAndServiceId(revisionId, serviceId)
				.orElseThrow(() -> new RevisionNotFoundException(revisionId));
	}

	private void validateNewRevision(DeployServiceRequest request) {
		if (request.image() == null || request.image().isBlank()
				|| request.cpu() == null
				|| request.memory() == null
				|| request.port() == null
				|| request.healthCheckPath() == null
				|| request.healthCheckPath().isBlank()
				|| request.replicas() == null) {
			throw new IllegalArgumentException(
					"image, cpu, memory, port, healthCheckPath, and replicas are required for a new revision");
		}
	}
}
