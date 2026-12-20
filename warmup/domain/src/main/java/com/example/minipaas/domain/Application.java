package com.example.minipaas.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;

/**
 * A group of components (web services and add-ons) that make up one product, deployed and
 * deleted together (ADR 0021). Its readiness is derived from its components; only whether it is
 * being deleted is stored.
 */
@Entity
@Table(name = "applications")
public class Application {

	@Id
	private UUID id;

	@Column(name = "tenant_id", nullable = false)
	private UUID tenantId;

	@Column(nullable = false, length = 100)
	private String name;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 30)
	private ApplicationStatus status;

	@Version
	@Column(nullable = false)
	private Long version;

	@Column(name = "created_at", nullable = false)
	private Instant createdAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	protected Application() {
	}

	public Application(UUID tenantId, String name) {
		this.id = UUID.randomUUID();
		this.tenantId = tenantId;
		this.name = name;
		this.status = ApplicationStatus.ACTIVE;
		this.createdAt = Instant.now();
		this.updatedAt = this.createdAt;
	}

	public boolean isDeletingOrDeleted() {
		return status != ApplicationStatus.ACTIVE;
	}

	public void markDeleting() {
		if (status == ApplicationStatus.ACTIVE) {
			this.status = ApplicationStatus.DELETING;
			this.updatedAt = Instant.now();
		}
	}

	/** Once every component is gone. */
	public void markDeleted() {
		if (status != ApplicationStatus.DELETED) {
			this.status = ApplicationStatus.DELETED;
			this.updatedAt = Instant.now();
		}
	}

	public UUID getId() { return id; }
	public UUID getTenantId() { return tenantId; }
	public String getName() { return name; }
	public ApplicationStatus getStatus() { return status; }
	public Long getVersion() { return version; }
	public Instant getCreatedAt() { return createdAt; }
	public Instant getUpdatedAt() { return updatedAt; }
}
