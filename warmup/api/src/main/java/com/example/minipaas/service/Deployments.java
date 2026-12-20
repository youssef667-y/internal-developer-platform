package com.example.minipaas.service;

import com.example.minipaas.domain.Deployment;
import com.example.minipaas.domain.DeploymentKind;
import com.example.minipaas.domain.DeploymentRepository;
import com.example.minipaas.domain.DeploymentStatus;
import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.RevisionRepository;
import com.example.minipaas.domain.Service;
import com.example.minipaas.domain.ServiceRepository;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Writes desired state: new revisions and the deployments that roll them out. Callers run inside
 * a transaction.
 */
@Component
class Deployments {

	private static final List<DeploymentStatus> ACTIVE_STATUSES =
			List.of(DeploymentStatus.PENDING, DeploymentStatus.IN_PROGRESS);

	private final ServiceRepository serviceRepository;
	private final RevisionRepository revisionRepository;
	private final DeploymentRepository deploymentRepository;

	Deployments(ServiceRepository serviceRepository, RevisionRepository revisionRepository,
			DeploymentRepository deploymentRepository) {
		this.serviceRepository = serviceRepository;
		this.revisionRepository = revisionRepository;
		this.deploymentRepository = deploymentRepository;
	}

	/**
	 * Validates the draft and saves it as the service's next revision.
	 */
	Revision saveNextRevision(Service service, RevisionDraft draft) {
		draft.validate();
		int number = revisionRepository.findHighestNumber(service.getId()) + 1;
		Revision revision = new Revision(service, number, draft.image(), draft.cpu(), draft.memory(), draft.port(),
				draft.healthCheckPath(), draft.env(), draft.secrets(), draft.addons());
		return revisionRepository.saveAndFlush(revision);
	}

	/**
	 * Points the service at {@code revision} and records a pending deployment for it. Only the
	 * latest deployment is rolled out; earlier ones still under way end here as superseded.
	 */
	DeploymentResponse start(Service service, Revision revision, int replicas, DeploymentKind kind) {
		service.requestDeployment(revision.getId(), replicas);
		serviceRepository.saveAndFlush(service);
		Deployment deployment = new Deployment(service.getId(), revision.getId(), kind);
		deploymentRepository.findByServiceIdAndStatusIn(service.getId(), ACTIVE_STATUSES)
				.forEach(active -> active.supersede(deployment.getId()));
		return DeploymentResponse.from(deploymentRepository.save(deployment), revision.getNumber());
	}
}
