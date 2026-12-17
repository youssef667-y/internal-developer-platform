package com.example.minipaas.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "deployments")
public class Deployment {

	@Id
	private UUID id;

	@Column(name = "service_id", nullable = false)
	private UUID serviceId;

	@Column(name = "revision_id", nullable = false)
	private UUID revisionId;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 30)
	private DeploymentStatus status;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 20)
	private DeploymentKind kind;

	@Column(name = "started_at")
	private Instant startedAt;

	@Column(name = "finished_at")
	private Instant finishedAt;

	@Column(name = "error")
	private String error;

	@Column(name = "created_at", nullable = false)
	private Instant createdAt;

	protected Deployment() {
	}

	public Deployment(UUID serviceId, UUID revisionId, DeploymentKind kind) {
		this.id = UUID.randomUUID();
		this.serviceId = serviceId;
		this.revisionId = revisionId;
		this.kind = kind;
		this.status = DeploymentStatus.PENDING;
		this.createdAt = Instant.now();
	}

	/**
	 * Whether the deployment is still under way: {@code PENDING} until the provider accepts the
	 * change, then {@code IN_PROGRESS} until the rollout finishes.
	 */
	public boolean isActive() {
		return status == DeploymentStatus.PENDING || status == DeploymentStatus.IN_PROGRESS;
	}

	/**
	 * The provider accepted the change and the rollout started. Only the first call counts.
	 */
	public void start() {
		if (status != DeploymentStatus.PENDING) {
			return;
		}
		this.status = DeploymentStatus.IN_PROGRESS;
		this.startedAt = Instant.now();
		this.error = null;
	}

	public void succeed() {
		if (!isActive()) {
			return;
		}
		if (startedAt == null) {
			this.startedAt = Instant.now();
		}
		this.status = DeploymentStatus.SUCCEEDED;
		this.finishedAt = Instant.now();
		this.error = null;
	}

	/**
	 * Ends the deployment as failed. Terminal: a failed deployment is not retried.
	 */
	public void fail(String message) {
		if (!isActive()) {
			return;
		}
		this.status = DeploymentStatus.FAILED;
		this.finishedAt = Instant.now();
		this.error = message;
	}

	/**
	 * A newer deployment of the same service replaced this one before it finished.
	 */
	public void supersede(UUID newerDeploymentId) {
		fail("Superseded by deployment " + newerDeploymentId + " before it finished");
	}

	/**
	 * Records a retryable error (for example AWS throttling) without ending the deployment.
	 */
	public void recordError(String message) {
		if (isActive()) {
			this.error = message;
		}
	}

	public UUID getId() { return id; }
	public UUID getServiceId() { return serviceId; }
	public UUID getRevisionId() { return revisionId; }
	public DeploymentStatus getStatus() { return status; }
	public DeploymentKind getKind() { return kind; }
	public Instant getStartedAt() { return startedAt; }
	public Instant getFinishedAt() { return finishedAt; }
	public String getError() { return error; }
	public Instant getCreatedAt() { return createdAt; }
}
