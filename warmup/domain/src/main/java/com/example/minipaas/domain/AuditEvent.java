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

	public UUID getId() { return id; }
	public Instant getOccurredAt() { return occurredAt; }
	public UUID getTenantId() { return tenantId; }
	public String getActor() { return actor; }
	public String getAction() { return action; }
	public UUID getServiceId() { return serviceId; }
	public Map<String, Object> getDetails() { return Collections.unmodifiableMap(details); }
}
