package com.example.minipaas.security;

import java.util.UUID;

/**
 * The signed-in user as the platform sees them.
 *
 * @param tenantId   the tenant the user acts for; null when the user belongs to no tenant
 * @param tenantName the tenant's name, the suffix of the {@code tenant-<name>} group
 * @param role       the user's highest role; null when the user has none
 */
public record PlatformUser(String subject, String username, UUID tenantId, String tenantName, Role role) {

	/** Whether the user may act at all: a member of exactly one tenant, with a role. */
	public boolean canAct() {
		return tenantId != null && role != null;
	}
}
