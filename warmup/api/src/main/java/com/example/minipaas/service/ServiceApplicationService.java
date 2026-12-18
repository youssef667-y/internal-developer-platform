package com.example.minipaas.service;

import com.example.minipaas.domain.Deployment;
import com.example.minipaas.domain.DeploymentKind;
import com.example.minipaas.domain.DeploymentRepository;
import com.example.minipaas.domain.DeploymentStatus;
import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.RevisionRepository;
import com.example.minipaas.domain.Service;
import com.example.minipaas.domain.ServiceRepository;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.annotation.Transactional;

/**
 * The API's use cases for services, revisions and deployments. Every write only changes desired
 * state in Postgres and returns; the reconciler does the work in AWS. Services are always loaded
 * through {@link ServiceLookup}, which scopes them to the current tenant.
 */
@org.springframework.stereotype.Service
public class ServiceApplicationService {

	private final ServiceRepository serviceRepository;
	private final RevisionRepository revisionRepository;
	private final DeploymentRepository deploymentRepository;
	private final ServiceLookup lookup;
	private final Deployments deployments;
	private final ImagePolicy imagePolicy;
	private final AuditLog auditLog;

	ServiceApplicationService(
			ServiceRepository serviceRepository,
			RevisionRepository revisionRepository,
			DeploymentRepository deploymentRepository,
			ServiceLookup lookup,
			Deployments deployments,
			ImagePolicy imagePolicy,
			AuditLog auditLog) {
		this.serviceRepository = serviceRepository;
		this.revisionRepository = revisionRepository;
		this.deploymentRepository = deploymentRepository;
		this.lookup = lookup;
		this.deployments = deployments;
		this.imagePolicy = imagePolicy;
		this.auditLog = auditLog;
	}

	@Transactional
	public ServiceResponse create(CreateServiceRequest request) {
		UUID tenantId = lookup.tenantId();
		if (serviceRepository.existsByTenantIdAndName(tenantId, request.name())) {
			throw new DuplicateServiceException(request.name());
		}
		RevisionDraft draft = new RevisionDraft(request.image(), request.cpu(), request.memory(), request.port(),
				request.healthCheckPath(), request.env(), Map.of());
		draft.validate();
		imagePolicy.check(draft.image());

		Service service = new Service(tenantId, request.name(), request.replicas());
		serviceRepository.saveAndFlush(service);
		Revision revision = revisionRepository.saveAndFlush(new Revision(service, 1, draft.image(), draft.cpu(),
				draft.memory(), draft.port(), draft.healthCheckPath(), draft.env()));
		service.setDesiredRevision(revision.getId());
		serviceRepository.saveAndFlush(service);
		deploymentRepository.save(new Deployment(service.getId(), revision.getId(), DeploymentKind.CREATE));
		auditLog.record("service.create", service.getId(),
				Map.of("name", service.getName(), "image", draft.image(), "replicas", service.getReplicas()));
		return toResponse(service);
	}

	@Transactional(readOnly = true)
	public Page<ServiceResponse> list(Pageable pageable) {
		return serviceRepository.findByTenantId(lookup.tenantId(), pageable).map(this::toResponse);
	}

	@Transactional(readOnly = true)
	public ServiceResponse get(UUID id) {
		return toResponse(lookup.service(id));
	}

	/**
	 * Deploys one of three things:
	 * <ul>
	 *   <li>an existing revision of the service, when {@code revisionId} is given;</li>
	 *   <li>a new revision: the desired revision with every other non-null field of the request
	 *       applied, so that deploying a new image needs only {@code image};</li>
	 *   <li>the desired revision at a new replica count, when only {@code replicas} is given.</li>
	 * </ul>
	 */
	@Transactional
	public DeploymentResponse deploy(UUID serviceId, DeployServiceRequest request) {
		Service service = lookup.liveService(serviceId);
		Revision revision;

		if (request.revisionId() != null) {
			if (request.changesRevision()) {
				throw new IllegalArgumentException(
						"revisionId cannot be combined with image, cpu, memory, port, healthCheckPath or env");
			}
			revision = lookup.revision(serviceId, request.revisionId());
		} else if (request.changesRevision()) {
			if (request.image() != null) {
				imagePolicy.check(request.image());
			}
			revision = deployments.saveNextRevision(service, RevisionDraft.of(lookup.desiredRevision(service)).with(request));
		} else if (request.replicas() != null) {
			revision = lookup.desiredRevision(service);
		} else {
			throw new IllegalArgumentException(
					"Nothing to deploy: give a revisionId, the revision fields to change, or replicas");
		}

		int replicas = request.replicas() == null ? service.getReplicas() : request.replicas();
		DeploymentResponse deployment = deployments.start(service, revision, replicas, DeploymentKind.DEPLOY);
		auditLog.record("service.deploy", serviceId, Map.of("revision", revision.getNumber(),
				"image", revision.getImage(), "replicas", replicas, "deployment", deployment.id()));
		return deployment;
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
		Service service = lookup.liveService(serviceId);
		RollbackRequest rollback = request == null ? RollbackRequest.PREVIOUS : request;
		UUID desiredRevisionId = service.getDesiredRevisionId();
		Revision target;

		if (rollback.revisionId() != null) {
			target = lookup.revision(serviceId, rollback.revisionId());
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
			target = lookup.revision(serviceId, previous.getRevisionId());
		}

		DeploymentResponse deployment = deployments.start(service, target, service.getReplicas(), DeploymentKind.ROLLBACK);
		auditLog.record("service.rollback", serviceId,
				Map.of("revision", target.getNumber(), "image", target.getImage(), "deployment", deployment.id()));
		return deployment;
	}

	@Transactional(readOnly = true)
	public Page<DeploymentResponse> deployments(UUID serviceId, Pageable pageable) {
		lookup.service(serviceId);
		Page<Deployment> page = deploymentRepository.findByServiceIdOrderByCreatedAtDesc(serviceId, pageable);
		Map<UUID, Integer> numbers = revisionNumbers(page.map(Deployment::getRevisionId).toList());
		return page.map(deployment -> DeploymentResponse.from(deployment, numbers.get(deployment.getRevisionId())));
	}

	@Transactional(readOnly = true)
	public Page<RevisionResponse> revisions(UUID serviceId, Pageable pageable) {
		Service service = lookup.service(serviceId);
		UUID liveRevisionId = liveRevisionId(serviceId);
		return revisionRepository.findByServiceId(serviceId, pageable)
				.map(revision -> RevisionResponse.from(revision, service.getDesiredRevisionId(), liveRevisionId));
	}

	@Transactional(readOnly = true)
	public RevisionResponse revision(UUID serviceId, UUID revisionId) {
		Service service = lookup.service(serviceId);
		return RevisionResponse.from(
				lookup.revision(serviceId, revisionId), service.getDesiredRevisionId(), liveRevisionId(serviceId));
	}

	@Transactional
	public ServiceResponse delete(UUID serviceId) {
		Service service = lookup.service(serviceId);
		service.markDeleting();
		serviceRepository.save(service);
		auditLog.record("service.delete", serviceId, Map.of("name", service.getName()));
		return toResponse(service);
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
}
