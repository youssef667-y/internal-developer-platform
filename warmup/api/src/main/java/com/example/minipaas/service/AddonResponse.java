package com.example.minipaas.service;

import com.example.minipaas.domain.Addon;
import com.example.minipaas.provider.aws.AwsCalls;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * An add-on as tenants see it. The references the reconciler recorded (secret ARN, security
 * group) stay inside the platform; the endpoint is a host name and port, not a credential.
 *
 * @param neededBy      names of the live services whose desired revision needs it
 * @param finalSnapshot where its data goes when it is deleted, once deletion was requested
 */
public record AddonResponse(
		UUID id,
		UUID applicationId,
		String name,
		String type,
		String plan,
		String status,
		String endpoint,
		String finalSnapshot,
		String message,
		List<String> neededBy,
		Instant createdAt,
		Instant updatedAt) {

	static AddonResponse from(Addon addon, List<String> neededBy) {
		return new AddonResponse(
				addon.getId(),
				addon.getApplicationId(),
				addon.getName(),
				addon.getType(),
				addon.getPlan(),
				addon.getStatus().name(),
				addon.getEndpoint(),
				addon.getFinalSnapshotName(),
				AwsCalls.maskAccountIds(addon.getLastError()),
				neededBy,
				addon.getCreatedAt(),
				addon.getUpdatedAt());
	}
}
