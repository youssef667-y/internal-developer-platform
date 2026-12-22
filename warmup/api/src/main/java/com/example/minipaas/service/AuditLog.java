package com.example.minipaas.service;

import com.example.minipaas.domain.AuditEvent;
import com.example.minipaas.domain.AuditEventRepository;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes and reads the audit log for the current tenant. Writes join the caller's transaction
 * (they are mandatory), so an entry exists exactly when the change it describes was committed.
 */
@Component
public class AuditLog {

	private final AuditEventRepository events;
	private final ServiceLookup lookup;
	private final CurrentActor actor;
	private final Clock clock;

	AuditLog(AuditEventRepository events, ServiceLookup lookup, CurrentActor actor) {
		this.events = events;
		this.lookup = lookup;
		this.actor = actor;
		this.clock = Clock.systemUTC();
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void record(String action, UUID serviceId, Map<String, ?> details) {
		events.save(new AuditEvent(clock.instant(), lookup.tenantId(), actor.name(), action, serviceId, details));
	}

	/** An event about an application, or one of its add-ons when {@code addonId} is set. */
	@Transactional(propagation = Propagation.MANDATORY)
	public void recordForApplication(String action, UUID applicationId, UUID addonId, Map<String, ?> details) {
		events.save(AuditEvent.ofApplication(clock.instant(), lookup.tenantId(), actor.name(), action, applicationId,
				addonId, details));
	}

	/** An event about a static site. */
	@Transactional(propagation = Propagation.MANDATORY)
	public void recordForSite(String action, UUID applicationId, UUID siteId, Map<String, ?> details) {
		events.save(AuditEvent.ofSite(clock.instant(), lookup.tenantId(), actor.name(), action, applicationId, siteId,
				details));
	}

	@Transactional(readOnly = true)
	public Page<AuditEventResponse> list(UUID serviceId, Pageable pageable) {
		UUID tenantId = lookup.tenantId();
		Page<AuditEvent> page;
		if (serviceId == null) {
			page = events.findByTenantIdOrderByOccurredAtDescIdDesc(tenantId, pageable);
		} else {
			lookup.service(serviceId); // another tenant's service is "not found", as everywhere else
			page = events.findByTenantIdAndServiceIdOrderByOccurredAtDescIdDesc(tenantId, serviceId, pageable);
		}
		return page.map(AuditEventResponse::from);
	}
}
