package com.example.minipaas.provider;

import java.util.UUID;

public record ServiceSpec(
		UUID serviceId,
		UUID tenantId,
		String name,
		int port,
		String healthCheckPath) {

	public ServiceSpec {
		if (serviceId == null || tenantId == null) {
			throw new IllegalArgumentException("serviceId and tenantId are required");
		}
		if (name == null || name.isBlank()) {
			throw new IllegalArgumentException("name is required");
		}
		if (port < 1 || port > 65535) {
			throw new IllegalArgumentException("port must be between 1 and 65535");
		}
		if (healthCheckPath == null || healthCheckPath.isBlank()) {
			throw new IllegalArgumentException("healthCheckPath is required");
		}
	}
}
