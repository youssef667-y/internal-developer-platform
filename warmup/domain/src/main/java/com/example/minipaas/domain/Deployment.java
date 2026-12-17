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

	@Column(name = "started_at")
	private Instant startedAt;

	@Column(name = "finished_at")
	private Instant finishedAt;

	@Column(name = "error")
	private String error;

	protected Deployment() {
	}

	public Deployment(UUID serviceId, UUID revisionId) {
		this.id = UUID.randomUUID();
		this.serviceId = serviceId;
		this.revisionId = revisionId;
		this.status = DeploymentStatus.PENDING;
	}

	public void start() {
		this.status = DeploymentStatus.IN_PROGRESS;
		this.startedAt = Instant.now();
		this.error = null;
	}

	public void succeed() {
		this.status = DeploymentStatus.SUCCEEDED;
		this.finishedAt = Instant.now();
		this.error = null;
	}

	public void fail(String message) {
		this.status = DeploymentStatus.FAILED;
		this.finishedAt = Instant.now();
		this.error = message;
	}

	public void rollback() {
		this.status = DeploymentStatus.ROLLED_BACK;
		this.finishedAt = Instant.now();
	}

	public UUID getId() { return id; }
	public UUID getServiceId() { return serviceId; }
	public UUID getRevisionId() { return revisionId; }
	public DeploymentStatus getStatus() { return status; }
	public Instant getStartedAt() { return startedAt; }
	public Instant getFinishedAt() { return finishedAt; }
	public String getError() { return error; }
}
