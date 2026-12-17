package com.example.minipaas.service;

import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.RevisionRepository;
import com.example.minipaas.domain.Service;
import com.example.minipaas.domain.ServiceRepository;
import com.example.minipaas.domain.Deployment;
import com.example.minipaas.domain.DeploymentRepository;
import com.example.minipaas.domain.DeploymentStatus;
import com.example.minipaas.provider.ecs.FargateTaskSize;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.annotation.Transactional;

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
		deploymentRepository.save(new Deployment(service.getId(), revision.getId()));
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

	@Transactional
	public DeploymentResponse deploy(UUID serviceId, DeployServiceRequest request) {
		Service service = findService(serviceId);
		if (service.isDeletingOrDeleted()) {
			throw new ServiceDeletingException(serviceId);
		}
		Revision revision;

		if (request.revisionId() != null) {
			revision = revisionRepository.findById(request.revisionId())
					.orElseThrow(() -> new RevisionNotFoundException(request.revisionId()));
			if (!revision.getService().getId().equals(serviceId)) {
				throw new IllegalArgumentException("Revision does not belong to the requested service");
			}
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
		service.requestDeployment(revision.getId(), replicas);
		serviceRepository.saveAndFlush(service);
		Deployment deployment = new Deployment(serviceId, revision.getId());
		// Only the latest deployment is rolled out; earlier ones still under way end here.
		deploymentRepository.findByServiceIdAndStatusIn(serviceId, ACTIVE_DEPLOYMENT_STATUSES)
				.forEach(active -> active.supersede(deployment.getId()));
		return DeploymentResponse.from(deploymentRepository.save(deployment));
	}

	@Transactional(readOnly = true)
	public Page<DeploymentResponse> deployments(UUID serviceId, Pageable pageable) {
		findService(serviceId);
		return deploymentRepository.findByServiceIdOrderByCreatedAtDesc(serviceId, pageable)
				.map(DeploymentResponse::from);
	}

	@Transactional
	public ServiceResponse delete(UUID serviceId) {
		Service service = findService(serviceId);
		service.markDeleting();
		serviceRepository.save(service);
		return toResponse(service);
	}

	private ServiceResponse toResponse(Service service) {
		Deployment latest = deploymentRepository.findFirstByServiceIdOrderByCreatedAtDesc(service.getId()).orElse(null);
		Integer latestRevision = latest == null
				? null
				: revisionRepository.findById(latest.getRevisionId()).map(Revision::getNumber).orElse(null);
		return ServiceResponse.from(service, ServiceConditions.of(service, latest, latestRevision));
	}

	private Service findService(UUID serviceId) {
		return serviceRepository.findById(serviceId)
				.filter(service -> service.getTenantId().equals(DEV_TENANT_ID))
				.orElseThrow(() -> new ServiceNotFoundException(serviceId));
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
