package com.example.minipaas.service;

import com.example.minipaas.domain.Service;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ServiceResponse(
		UUID id,
		UUID tenantId,
		UUID applicationId,
		String name,
		String type,
		String status,
		UUID desiredRevisionId,
		Integer desiredRevisionNumber,
		Integer liveRevisionNumber,
		int replicas,
		long generation,
		long observedGeneration,
		String url,
		Integer runningReplicas,
		List<ConditionResponse> conditions,
		Instant createdAt,
		Instant updatedAt) {

	/**
	 * @param desiredRevisionNumber the number of the revision the service should run
	 * @param liveRevisionNumber    the number of the revision of its last successful deployment
	 */
	public static ServiceResponse from(Service service, Integer desiredRevisionNumber, Integer liveRevisionNumber,
			List<ConditionResponse> conditions) {
		return new ServiceResponse(
				service.getId(),
				service.getTenantId(),
				service.getApplicationId(),
				service.getName(),
				service.getType(),
				service.getStatus().name(),
				service.getDesiredRevisionId(),
				desiredRevisionNumber,
				liveRevisionNumber,
				service.getReplicas(),
				service.getGeneration(),
				service.getObservedGeneration(),
				service.getUrl(),
				service.getRunningReplicas(),
				conditions,
				service.getCreatedAt(),
				service.getUpdatedAt());
	}
}
