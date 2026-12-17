package com.example.minipaas.service;

import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.RevisionRepository;
import com.example.minipaas.domain.Service;
import com.example.minipaas.domain.ServiceRepository;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The one place where the API loads services and revisions, always scoped to the
 * {@link CurrentTenant}. A service of another tenant, or a revision of another service, is
 * reported as not found, so ids from elsewhere reveal nothing.
 */
@Component
class ServiceLookup {

	private final ServiceRepository serviceRepository;
	private final RevisionRepository revisionRepository;
	private final CurrentTenant currentTenant;

	ServiceLookup(ServiceRepository serviceRepository, RevisionRepository revisionRepository,
			CurrentTenant currentTenant) {
		this.serviceRepository = serviceRepository;
		this.revisionRepository = revisionRepository;
		this.currentTenant = currentTenant;
	}

	UUID tenantId() {
		return currentTenant.id();
	}

	Service service(UUID serviceId) {
		UUID tenantId = currentTenant.id();
		return serviceRepository.findById(serviceId)
				.filter(service -> service.getTenantId().equals(tenantId))
				.orElseThrow(() -> new ServiceNotFoundException(serviceId));
	}

	/**
	 * A service whose desired state can still change: not deleted and not being deleted.
	 */
	Service liveService(UUID serviceId) {
		Service service = service(serviceId);
		if (service.isDeletingOrDeleted()) {
			throw new ServiceDeletingException(serviceId);
		}
		return service;
	}

	Revision revision(UUID serviceId, UUID revisionId) {
		return revisionRepository.findByIdAndServiceId(revisionId, serviceId)
				.orElseThrow(() -> new RevisionNotFoundException(revisionId));
	}

	Revision desiredRevision(Service service) {
		if (service.getDesiredRevisionId() == null) {
			throw new IllegalStateException("Service " + service.getId() + " has no desired revision");
		}
		return revision(service.getId(), service.getDesiredRevisionId());
	}
}
