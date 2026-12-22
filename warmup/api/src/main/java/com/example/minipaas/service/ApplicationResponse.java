package com.example.minipaas.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * An application with its components and the conditions derived from them (ADR 0021).
 *
 * @param status     ACTIVE, DELETING or DELETED: what was asked of the application
 * @param state      READY, PROGRESSING, DEGRADED, EMPTY, DELETING or DELETED: what its components
 *                   add up to, for lists that show a single word
 * @param components     services, then add-ons, then sites, each in creation order
 * @param finalSnapshots the snapshot kept for each database deleted from the application: where
 *                       its data is once the database is gone
 */
public record ApplicationResponse(
		UUID id,
		String name,
		String status,
		String state,
		List<ConditionResponse> conditions,
		List<ComponentResponse> components,
		List<FinalSnapshotResponse> finalSnapshots,
		Instant createdAt,
		Instant updatedAt) {

	/**
	 * The final snapshot of a deleted database.
	 *
	 * @param taken false while the database is still being deleted, true once the snapshot exists
	 */
	public record FinalSnapshotResponse(String addon, String snapshot, boolean taken) {
	}

	/**
	 * One component.
	 *
	 * @param kind    {@code service}, {@code addon} or {@code site}
	 * @param type    {@code web-service}, {@code postgres} or {@code static-site}
	 * @param ready   whether it does what was asked of it: a service running its desired revision,
	 *                an add-on available, a site serving its desired build
	 * @param message why it is not ready, when known
	 * @param needs   for a service, the add-ons its desired revision needs
	 * @param api     for a site, the web service its {@code /api/*} goes to
	 */
	public record ComponentResponse(
			String kind,
			UUID id,
			String name,
			String type,
			String status,
			boolean ready,
			String message,
			String url,
			List<AddonNeeds.NeedResponse> needs,
			String api) {
	}
}
