package com.example.minipaas.service;

import com.example.minipaas.domain.Addon;
import com.example.minipaas.domain.Revision;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * An immutable revision of a service.
 *
 * @param secrets the names of the secrets the revision uses; never values or where they are stored
 * @param desired whether the service's desired state points at this revision
 * @param live    whether this is the revision of the service's last successful deployment, the one
 *                serving traffic unless a newer rollout has since replaced it
 */
public record RevisionResponse(
		UUID id,
		UUID serviceId,
		int number,
		String image,
		int cpu,
		int memory,
		int port,
		String healthCheckPath,
		Map<String, String> env,
		List<String> secrets,
		List<AddonNeeds.NeedResponse> needs,
		boolean desired,
		boolean live,
		Instant createdAt) {

	static RevisionResponse from(Revision revision, UUID desiredRevisionId, UUID liveRevisionId,
			Map<UUID, Addon> addons) {
		return new RevisionResponse(
				revision.getId(),
				revision.getService().getId(),
				revision.getNumber(),
				revision.getImage(),
				revision.getCpu(),
				revision.getMemory(),
				revision.getPort(),
				revision.getHealthCheckPath(),
				revision.getEnv(),
				revision.getSecrets().keySet().stream().sorted().toList(),
				AddonNeeds.describe(revision, addons),
				revision.getId().equals(desiredRevisionId),
				revision.getId().equals(liveRevisionId),
				revision.getCreatedAt());
	}
}
