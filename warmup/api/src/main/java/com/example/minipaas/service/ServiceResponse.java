package com.example.minipaas.service;

import com.example.minipaas.domain.Service;
import java.time.Instant;
import java.util.UUID;

public record ServiceResponse(
		UUID id,
		UUID tenantId,
		String name,
		String type,
		String status,
		UUID desiredRevisionId,
		int replicas,
		long generation,
		long observedGeneration,
		String url,
		Instant createdAt,
		Instant updatedAt) {

	public static ServiceResponse from(Service service) {
		return new ServiceResponse(
				service.getId(),
				service.getTenantId(),
				service.getName(),
				service.getType(),
				service.getStatus().name(),
				service.getDesiredRevisionId(),
				service.getReplicas(),
				service.getGeneration(),
				service.getObservedGeneration(),
				service.getUrl(),
				service.getCreatedAt(),
				service.getUpdatedAt());
	}
}
