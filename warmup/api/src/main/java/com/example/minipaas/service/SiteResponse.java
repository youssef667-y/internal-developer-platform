package com.example.minipaas.service;

import com.example.minipaas.domain.Site;
import com.example.minipaas.domain.SiteRevision;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A static site (ADR 0024).
 *
 * @param status          CREATING, DEPLOYING, LIVE, DEGRADED, DELETING or DELETED
 * @param ready           whether CloudFront serves the desired build, cache cleared
 * @param url             the site's HTTPS address, once its distribution exists
 * @param api             the web service {@code /api/*} goes to, if any
 * @param liveRevision    the build CloudFront serves
 * @param desiredRevision the build it should serve
 * @param message         why it is not ready, when known
 * @param revisions       the latest builds, newest first
 */
public record SiteResponse(
		UUID id,
		UUID applicationId,
		String name,
		String status,
		boolean ready,
		String url,
		String api,
		Integer liveRevision,
		Integer desiredRevision,
		String message,
		List<RevisionSummary> revisions,
		Instant createdAt,
		Instant updatedAt) {

	/** One uploaded build. */
	public record RevisionSummary(
			int number, int files, long bytes, String createdBy, Instant createdAt, boolean live, boolean desired) {

		static RevisionSummary from(SiteRevision revision, Site site) {
			return new RevisionSummary(revision.getNumber(), revision.getFileCount(), revision.getTotalBytes(),
					revision.getCreatedBy(), revision.getCreatedAt(), revision.getId().equals(site.getLiveRevisionId()),
					revision.getId().equals(site.getDesiredRevisionId()));
		}
	}
}
