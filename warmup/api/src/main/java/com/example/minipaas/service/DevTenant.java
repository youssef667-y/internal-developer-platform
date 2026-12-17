package com.example.minipaas.service;

import java.util.UUID;

/**
 * The fixed development tenant of Phase 1, used when authentication is off.
 */
public final class DevTenant implements CurrentTenant {

	public static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

	@Override
	public UUID id() {
		return ID;
	}
}
