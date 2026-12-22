package com.example.minipaas.provider.site;

import java.util.UUID;

/**
 * What a static site should look like (ADR 0024).
 *
 * @param revisionId     the build to serve: the distribution's S3 origin points at its prefix
 * @param generation     raised by every change of what is served; the cache is invalidated once
 *                       per generation
 * @param apiHost        the host of the web service {@code /api/*} goes to, or null for none
 * @param distributionId the distribution recorded for the site, or null if none is known yet
 */
public record SiteSpec(
		UUID siteId,
		UUID tenantId,
		UUID applicationId,
		String name,
		UUID revisionId,
		long generation,
		String apiHost,
		String distributionId) {
}
