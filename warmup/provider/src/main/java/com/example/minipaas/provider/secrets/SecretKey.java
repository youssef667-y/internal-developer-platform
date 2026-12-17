package com.example.minipaas.provider.secrets;

import java.util.UUID;

/**
 * Identifies one secret of one service. Secrets are named
 * {@code paas/{tenantId}/{serviceId}/{name}}, which keeps tenants apart and lets IAM policies
 * scope access by name prefix.
 */
public record SecretKey(UUID tenantId, UUID serviceId, String name) {

	public static final String PREFIX = "paas/";

	public SecretKey {
		if (tenantId == null || serviceId == null || name == null || name.isBlank()) {
			throw new IllegalArgumentException("tenantId, serviceId and name are required");
		}
	}

	/** The secret's name in the secret store. */
	public String secretName() {
		return servicePrefix(tenantId, serviceId) + name;
	}

	/** The name prefix shared by every secret of a service. */
	public static String servicePrefix(UUID tenantId, UUID serviceId) {
		return PREFIX + tenantId + "/" + serviceId + "/";
	}
}
