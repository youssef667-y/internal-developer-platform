package com.example.minipaas.service;

import com.example.minipaas.domain.AuditEvent;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record AuditEventResponse(
		UUID id, Instant occurredAt, String actor, String action, UUID serviceId, UUID applicationId, UUID addonId,
		UUID siteId, Map<String, Object> details) {

	static AuditEventResponse from(AuditEvent event) {
		return new AuditEventResponse(event.getId(), event.getOccurredAt(), event.getActor(), event.getAction(),
				event.getServiceId(), event.getApplicationId(), event.getAddonId(), event.getSiteId(), event.getDetails());
	}
}
