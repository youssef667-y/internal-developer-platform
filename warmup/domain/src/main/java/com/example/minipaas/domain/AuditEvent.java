package com.example.minipaas.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * One entry of the audit log: who did what to which service, and when. Entries are never changed
 * or removed (the table refuses it), and their details hold names, never secret or variable values.
 */
@Entity
@Immutable
@Table(name = "audit_events")
public class AuditEvent {

	/** The actor of everything the reconciler concludes on its own. */
	public static final String RECONCILER = "reconciler";

	@Id
	private UUID id;

	@Column(name = "occurred_at", nullable = false)
	private Instant occurredAt;

	@Column(name = "tenant_id", nullable = false)
	private UUID tenantId;

	@Column(nullable = false, length = 128)
	private String actor;

	@Column(nullable = false, length = 64)
	private String action;

	@Column(name = "service_id")
	private UUID serviceId;

	@Column(name = "application_id")
	private UUID applicationId;

	@Column(name = "addon_id")
	private UUID addonId;

	@Column(name = "site_id")
	private UUID siteId;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(nullable = false)
	private Map<String, Object> details = new LinkedHashMap<>();

	protected AuditEvent() {
	}

	public AuditEvent(Instant occurredAt, UUID tenantId, String actor, String action, UUID serviceId,
			Map<String, ?> details) {
		this.id = UUID.randomUUID();
		this.occurredAt = occurredAt;
		this.tenantId = tenantId;
		this.actor = actor.length() > 128 ? actor.substring(0, 128) : actor;
		this.action = action;
		this.serviceId = serviceId;
		this.details = details == null ? new LinkedHashMap<>() : new LinkedHashMap<>(details);
	}

	/** An event about an application, or one of its add-ons when {@code addonId} is set. */
	public static AuditEvent ofApplication(Instant occurredAt, UUID tenantId, String actor, String action,
			UUID applicationId, UUID addonId, Map<String, ?> details) {
		AuditEvent event = new AuditEvent(occurredAt, tenantId, actor, action, null, details);
		event.applicationId = applicationId;
		event.addonId = addonId;
		return event;
	}

	/** An event about a static site of an application. */
	public static AuditEvent ofSite(Instant occurredAt, UUID tenantId, String actor, String action,
			UUID applicationId, UUID siteId, Map<String, ?> details) {
		AuditEvent event = ofApplication(occurredAt, tenantId, actor, action, applicationId, null, details);
		event.siteId = siteId;
		return event;
	}

	public UUID getId() { return id; }
	public Instant getOccurredAt() { return occurredAt; }
	public UUID getTenantId() { return tenantId; }
	public String getActor() { return actor; }
	public String getAction() { return action; }
	public UUID getServiceId() { return serviceId; }
	public UUID getApplicationId() { return applicationId; }
	public UUID getAddonId() { return addonId; }
	public UUID getSiteId() { return siteId; }
	public Map<String, Object> getDetails() { return Collections.unmodifiableMap(details); }
}
