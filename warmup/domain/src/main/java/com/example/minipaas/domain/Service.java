package com.example.minipaas.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.Objects;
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

	/**
	 * Lease expiry or retry time. Read-only here: the lease columns are written only by the
	 * lease queries in {@link ServiceRepository}, so an entity update can never clobber a lease.
	 */
	@Column(name = "locked_until", insertable = false, updatable = false)
	private Instant lockedUntil;

	/**
	 * Optimistic lock. A wrapper type so that Spring Data treats a service with an assigned id
	 * but no version as new and persists it instead of merging it.
	 */
	@Version
	@Column(nullable = false)
	private Long version;

	@Column(name = "url")
	private String url;

	@Column(name = "last_error")
	private String lastError;

	@Column(name = "running_replicas")
	private Integer runningReplicas;

	@Column(name = "created_at", nullable = false)
	private Instant createdAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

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

	/** A service that is a component of an application (ADR 0021). */
	public Service(UUID tenantId, UUID applicationId, String name, int replicas) {
		this(tenantId, name, replicas);
		this.applicationId = applicationId;
	}

	public void setDesiredRevision(UUID revisionId) {
		this.desiredRevisionId = revisionId;
		this.updatedAt = Instant.now();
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

	public boolean isDeletingOrDeleted() {
		return status == ServiceStatus.DELETING || status == ServiceStatus.DELETED;
	}

	/**
	 * Records that the provider has converged to {@code reconciledGeneration}, the generation the
	 * reconciler read when it started. If the API requested a newer generation in the meantime,
	 * the service stays out of date and is reconciled again.
	 */
	public void markObserved(long reconciledGeneration) {
		if (isDeletingOrDeleted()) {
			return;
		}
		long observed = Math.max(observedGeneration, reconciledGeneration);
		ServiceStatus next = observed >= generation ? ServiceStatus.RUNNING : status;
		String error = next == ServiceStatus.RUNNING ? null : lastError;
		if (observed != observedGeneration || next != status || !Objects.equals(error, lastError)) {
			this.observedGeneration = observed;
			this.status = next;
			this.lastError = error;
			this.updatedAt = Instant.now();
		}
	}

	/**
	 * Records that a rollout is under way.
	 */
	public void markDeploying() {
		if (isDeletingOrDeleted() || status == ServiceStatus.DEPLOYING) {
			return;
		}
		this.status = ServiceStatus.DEPLOYING;
		this.updatedAt = Instant.now();
	}

	/**
	 * Records that the deployment of {@code reconciledGeneration} failed for good. The generation
	 * counts as observed, so the reconciler stops retrying it; the previous revision keeps
	 * serving, if there is one.
	 */
	public void markDeploymentFailed(long reconciledGeneration, String error) {
		if (isDeletingOrDeleted()) {
			return;
		}
		this.observedGeneration = Math.max(observedGeneration, reconciledGeneration);
		this.status = ServiceStatus.DEGRADED;
		this.lastError = error;
		this.updatedAt = Instant.now();
	}

	/**
	 * Records a failed reconcile. A service being torn down stays {@code DELETING} so that the
	 * teardown is retried instead of the service being redeployed.
	 */
	public void markDegraded(String error) {
		if (isDeletingOrDeleted()) {
			if (!Objects.equals(lastError, error)) {
				this.lastError = error;
			}
			return;
		}
		if (status == ServiceStatus.DEGRADED && Objects.equals(lastError, error)) {
			return;
		}
		this.status = ServiceStatus.DEGRADED;
		this.lastError = error;
		this.updatedAt = Instant.now();
	}

	/**
	 * Records the number of running tasks last observed. Not a desired-state change, so
	 * {@code updatedAt} is left alone.
	 */
	public void recordRunningReplicas(int running) {
		if (runningReplicas == null || runningReplicas != running) {
			this.runningReplicas = running;
		}
	}

	public void markDeleted() {
		this.observedGeneration = this.generation;
		this.status = ServiceStatus.DELETED;
		this.url = null;
		this.lastError = null;
		this.runningReplicas = 0;
		this.updatedAt = Instant.now();
	}

	/**
	 * Records where the service is reachable, as reported by the provider's routing.
	 */
	public void recordUrl(String url) {
		if (isDeletingOrDeleted() || Objects.equals(this.url, url)) {
			return;
		}
		this.url = url;
		this.updatedAt = Instant.now();
	}

	public UUID getId() { return id; }
	public UUID getTenantId() { return tenantId; }
	public UUID getApplicationId() { return applicationId; }
	public String getName() { return name; }
	public String getType() { return type; }
	public ServiceStatus getStatus() { return status; }
	public UUID getDesiredRevisionId() { return desiredRevisionId; }
	public int getReplicas() { return replicas; }
	public long getGeneration() { return generation; }
	public long getObservedGeneration() { return observedGeneration; }
	public Instant getLockedUntil() { return lockedUntil; }
	public Long getVersion() { return version; }
	public String getUrl() { return url; }
	public String getLastError() { return lastError; }
	public Integer getRunningReplicas() { return runningReplicas; }
	public Instant getCreatedAt() { return createdAt; }
	public Instant getUpdatedAt() { return updatedAt; }
}
