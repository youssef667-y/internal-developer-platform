package com.example.minipaas.service;

import com.example.minipaas.domain.Deployment;
import java.time.Instant;
import java.util.UUID;

/**
 * @param kind           why the deployment was made: {@code CREATE}, {@code DEPLOY} or {@code ROLLBACK}
 * @param revisionNumber the number of the deployed revision, for display
 */
public record DeploymentResponse(
		UUID id,
		UUID serviceId,
		UUID revisionId,
		Integer revisionNumber,
		String kind,
		String status,
		Instant startedAt,
		Instant finishedAt,
		String error,
		Instant createdAt) {

	public static DeploymentResponse from(Deployment deployment, Integer revisionNumber) {
		return new DeploymentResponse(
				deployment.getId(),
				deployment.getServiceId(),
				deployment.getRevisionId(),
				revisionNumber,
				deployment.getKind().name(),
				deployment.getStatus().name(),
				deployment.getStartedAt(),
				deployment.getFinishedAt(),
				deployment.getError(),
				deployment.getCreatedAt());
	}
}
