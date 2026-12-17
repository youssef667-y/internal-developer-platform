package com.example.minipaas.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The secrets of the service's desired revision: names and when each was last set, never values
 * or where they are stored.
 */
public record SecretsResponse(UUID serviceId, int revisionNumber, List<SecretMetadata> secrets) {

	public record SecretMetadata(String name, Instant updatedAt) {
	}
}
