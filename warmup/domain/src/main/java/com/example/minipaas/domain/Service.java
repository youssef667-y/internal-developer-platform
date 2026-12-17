package com.example.minipaas.domain;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "services")
public class Service {

	@Id
	private UUID id;

	@Column(name = "tenant_id", nullable = false)
	private UUID tenantId;

	@Column(name = "application_id")
	private UUID applicationId;

	@Column(nullable = false, length = 100)
	private String name;

	@Column(nullable = false, length = 50)
	private String type;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 30)
	private ServiceStatus status;

	@Column(name = "desired_revision_id")
	private UUID desiredRevisionId;

	@Column(nullable = false)
	private int replicas;

	@Column(nullable = false)
	private long generation;

	@Column(name = "observed_generation", nullable = false)
	private long observedGeneration;

	@Column(name = "locked_until")
	private Instant lockedUntil;

	@Column(name = "created_at", nullable = false)
	private Instant createdAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	@OneToMany(mappedBy = "service", cascade = CascadeType.PERSIST, orphanRemoval = false)
	private List<Revision> revisions = new ArrayList<>();

	protected Service() {
	}

	public Service(UUID tenantId, String name, int replicas) {
		this.id = UUID.randomUUID();
		this.tenantId = tenantId;
		this.name = name;
		this.type = "web-service";
		this.status = ServiceStatus.PENDING;
		this.replicas = replicas;
		this.generation = 1;
		this.observedGeneration = 0;
		this.createdAt = Instant.now();
		this.updatedAt = this.createdAt;
	}

	public void setDesiredRevision(UUID revisionId) {
		this.desiredRevisionId = revisionId;
		this.updatedAt = Instant.now();
	}

	public void addRevision(Revision revision) {
		revisions.add(revision);
	}

	public void requestDeployment(UUID revisionId) {
		requestDeployment(revisionId, this.replicas);
	}

	public void requestDeployment(UUID revisionId, int replicas) {
		if (status == ServiceStatus.DELETING || status == ServiceStatus.DELETED) {
			throw new IllegalStateException("Cannot deploy a deleted service");
		}
		this.desiredRevisionId = revisionId;
		this.replicas = replicas;
		this.generation++;
		this.status = ServiceStatus.DEPLOYING;
		this.updatedAt = Instant.now();
	}

	public void markDeleting() {
		if (status != ServiceStatus.DELETING && status != ServiceStatus.DELETED) {
			this.status = ServiceStatus.DELETING;
			this.generation++;
			this.updatedAt = Instant.now();
		}
	}

	public void markObserved() {
		this.observedGeneration = this.generation;
		this.status = ServiceStatus.RUNNING;
		this.updatedAt = Instant.now();
	}

	public void markDegraded() {
		this.status = ServiceStatus.DEGRADED;
		this.updatedAt = Instant.now();
	}

	public void markDeleted() {
		this.observedGeneration = this.generation;
		this.status = ServiceStatus.DELETED;
		this.updatedAt = Instant.now();
	}

	public UUID getId() { return id; }
	public UUID getTenantId() { return tenantId; }
	public String getName() { return name; }
	public String getType() { return type; }
	public ServiceStatus getStatus() { return status; }
	public UUID getDesiredRevisionId() { return desiredRevisionId; }
	public int getReplicas() { return replicas; }
	public long getGeneration() { return generation; }
	public long getObservedGeneration() { return observedGeneration; }
	public Instant getCreatedAt() { return createdAt; }
	public Instant getUpdatedAt() { return updatedAt; }
}
