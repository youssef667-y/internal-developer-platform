package com.example.minipaas.service;

import com.example.minipaas.domain.Deployment;
import java.time.Instant;
import java.util.UUID;

public record DeploymentResponse(
		UUID id,
		UUID serviceId,
		UUID revisionId,
		String status,
		Instant startedAt,
		Instant finishedAt,
		String error,
		Instant createdAt) {

	public static DeploymentResponse from(Deployment deployment) {
		return new DeploymentResponse(
				deployment.getId(),
				deployment.getServiceId(),
				deployment.getRevisionId(),
				deployment.getStatus().name(),
				deployment.getStartedAt(),
				deployment.getFinishedAt(),
				deployment.getError(),
				deployment.getCreatedAt());
	}
}
