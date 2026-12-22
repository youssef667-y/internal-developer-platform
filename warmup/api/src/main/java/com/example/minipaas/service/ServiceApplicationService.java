package com.example.minipaas.service;

import com.example.minipaas.domain.Addon;
import com.example.minipaas.domain.Application;
import com.example.minipaas.domain.ApplicationRepository;
import com.example.minipaas.domain.Deployment;
import com.example.minipaas.domain.DeploymentKind;
import com.example.minipaas.domain.DeploymentRepository;
import com.example.minipaas.domain.DeploymentStatus;
import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.RevisionRepository;
import com.example.minipaas.domain.Service;
import com.example.minipaas.domain.ServiceRepository;
import com.example.minipaas.domain.Site;
import com.example.minipaas.domain.SiteRepository;
import com.example.minipaas.domain.SiteStatus;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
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
	private final ApplicationRepository applicationRepository;
	private final ServiceLookup lookup;
	private final Deployments deployments;
	private final ImagePolicy imagePolicy;
	private final AuditLog auditLog;
	private final AddonNeeds needs;
	private final SiteRepository siteRepository;

	ServiceApplicationService(
			ServiceRepository serviceRepository,
			RevisionRepository revisionRepository,
			DeploymentRepository deploymentRepository,
			ApplicationRepository applicationRepository,
			ServiceLookup lookup,
			Deployments deployments,
			ImagePolicy imagePolicy,
			AuditLog auditLog,
			AddonNeeds needs,
			SiteRepository siteRepository) {
		this.serviceRepository = serviceRepository;
		this.revisionRepository = revisionRepository;
		this.deploymentRepository = deploymentRepository;
		this.applicationRepository = applicationRepository;
		this.lookup = lookup;
		this.deployments = deployments;
		this.imagePolicy = imagePolicy;
		this.auditLog = auditLog;
		this.needs = needs;
		this.siteRepository = siteRepository;
	}

	@Transactional
	public ServiceResponse create(CreateServiceRequest request) {
		UUID tenantId = lookup.tenantId();
		UUID applicationId = request.applicationId();
		if (applicationId != null) {
			Application application = applicationRepository.findByIdAndTenantId(applicationId, tenantId)
					.orElseThrow(() -> PlatformException.notFound("APPLICATION_NOT_FOUND",
							"Application " + applicationId + " was not found"));
			if (application.isDeletingOrDeleted()) {
				throw PlatformException.conflict("APPLICATION_DELETING", "The application is being deleted");
			}
		}
		if (serviceRepository.existsByTenantIdAndName(tenantId, request.name())) {
			throw new DuplicateServiceException(request.name());
		}
		RevisionDraft draft = new RevisionDraft(request.image(), request.cpu(), request.memory(), request.port(),
				request.healthCheckPath(), request.env(), Map.of(), needs.resolve(applicationId, request.needs()));
		draft.validate();
		imagePolicy.check(draft.image());

		Service service = applicationId == null
				? new Service(tenantId, request.name(), request.replicas())
				: new Service(tenantId, applicationId, request.name(), request.replicas());
		serviceRepository.saveAndFlush(service);
		Revision revision = revisionRepository.saveAndFlush(new Revision(service, 1, draft.image(), draft.cpu(),
				draft.memory(), draft.port(), draft.healthCheckPath(), draft.env(), draft.secrets(), draft.addons()));
		service.setDesiredRevision(revision.getId());
		serviceRepository.saveAndFlush(service);
		deploymentRepository.save(new Deployment(service.getId(), revision.getId(), DeploymentKind.CREATE));
		Map<String, Object> details = new LinkedHashMap<>(
				Map.of("name", service.getName(), "image", draft.image(), "replicas", service.getReplicas()));
		if (!draft.addons().isEmpty()) {
			details.put("addons", new TreeMap<>(draft.addons()).keySet());
		}
		auditLog.record("service.create", service.getId(), details);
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
						"revisionId cannot be combined with image, cpu, memory, port, healthCheckPath, env or needs");
			}
			revision = lookup.revision(serviceId, request.revisionId());
			needs.requireLive(revision);
		} else if (request.changesRevision()) {
			if (request.image() != null) {
				imagePolicy.check(request.image());
			}
			RevisionDraft draft = RevisionDraft.of(lookup.desiredRevision(service)).with(request);
			if (request.needs() != null) {
				draft = draft.withAddons(needs.resolve(service.getApplicationId(), request.needs()));
			}
			revision = deployments.saveNextRevision(service, draft);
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
		needs.requireLive(target);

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
		Page<Revision> page = revisionRepository.findByServiceId(serviceId, pageable);
		Map<UUID, Addon> addons = needs.addonsOf(page.getContent());
		return page.map(revision -> RevisionResponse.from(revision, service.getDesiredRevisionId(), liveRevisionId, addons));
	}

	@Transactional(readOnly = true)
	public RevisionResponse revision(UUID serviceId, UUID revisionId) {
		Service service = lookup.service(serviceId);
		Revision revision = lookup.revision(serviceId, revisionId);
		return RevisionResponse.from(revision, service.getDesiredRevisionId(), liveRevisionId(serviceId),
				needs.addonsOf(List.of(revision)));
	}

	@Transactional
	public ServiceResponse delete(UUID serviceId) {
		Service service = lookup.service(serviceId);
		// A site whose /api/* goes here would be left calling nothing (ADR 0024). Deleting the whole
		// application deletes both together.
		List<String> sites = siteRepository.findByApiServiceIdAndStatusNot(serviceId, SiteStatus.DELETED).stream()
				.filter(site -> !site.isDeletingOrDeleted())
				.map(Site::getName)
				.sorted()
				.toList();
		if (!sites.isEmpty() && !service.isDeletingOrDeleted()) {
			throw PlatformException.conflict("SERVICE_IN_USE", "Service '" + service.getName()
					+ "' serves /api/* for site " + String.join(", ", sites) + ": delete the site first");
		}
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
		String waitingFor = null;
		if (latest != null && latest.getStatus() == DeploymentStatus.PENDING) {
			Revision pending = revisionRepository.findById(latest.getRevisionId()).orElse(null);
			if (pending != null && !pending.getAddons().isEmpty()) {
				waitingFor = AddonNeeds.waitingFor(pending, needs.addonsOf(List.of(pending)));
			}
		}
		return ServiceResponse.from(
				service,
				numberOf(numbers, service.getDesiredRevisionId()),
				numberOf(numbers, liveRevisionId),
				ServiceConditions.of(service, latest, numberOf(numbers, latestRevisionId), waitingFor));
	}

	private static Integer numberOf(Map<UUID, Integer> numbers, UUID revisionId) {
		return revisionId == null ? null : numbers.get(revisionId);
	}
}
