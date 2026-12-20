package com.example.minipaas.provider;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * A service at the revision being reconciled.
 *
 * @param addons the add-ons the revision needs, resolved to what must be wired in (ADR 0021),
 *               sorted by variable name
 */
public record ServiceSpec(
		UUID serviceId,
		UUID tenantId,
		String name,
		int port,
		String healthCheckPath,
		List<AddonBinding> addons) {

	public ServiceSpec(UUID serviceId, UUID tenantId, String name, int port, String healthCheckPath) {
		this(serviceId, tenantId, name, port, healthCheckPath, List.of());
	}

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
		addons = addons == null ? List.of()
				: addons.stream().sorted(Comparator.comparing(AddonBinding::envName)).toList();
	}
}
