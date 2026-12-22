package com.example.minipaas.provider.site;

import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import java.util.List;
import java.util.UUID;

/**
 * Stores static site builds and serves them through a CDN (ADR 0024), next to
 * {@code ComputeProvider} and {@code DatabaseProvider}. {@link #ensureSite} and
 * {@link #deleteSite} are idempotent and do at most one slow step per call; the reconciler calls
 * again while the CDN works.
 */
public interface SiteProvider {

	/**
	 * The header the CDN sends to the load balancer with {@code /api/*} requests, naming the web
	 * service they are for: the load balancer cannot route them by host, because the CDN talks to
	 * it by its own name. The compute provider adds a listener rule for it next to the host rule.
	 */
	String SERVICE_HOST_HEADER = "X-Paas-Service-Host";

	/**
	 * A provider for a platform without static site infrastructure: every call fails with
	 * {@code reason}.
	 */
	static SiteProvider unavailable(String reason) {
		return new SiteProvider() {
			@Override
			public void uploadRevision(UUID siteId, UUID revisionId, List<SiteFile> files) {
				throw new ProviderFailure(ProviderOperation.UPLOAD_SITE, reason);
			}

			@Override
			public SiteState ensureSite(SiteSpec spec) {
				throw new ProviderFailure(ProviderOperation.ENSURE_SITE, reason);
			}

			@Override
			public boolean deleteSite(SiteSpec spec) {
				throw new ProviderFailure(ProviderOperation.DELETE_SITE, reason);
			}
		};
	}

	/**
	 * Stores one build under its own prefix, replacing anything a failed earlier attempt left
	 * there. Builds are never changed afterwards, so a rollback only points the CDN back at an
	 * older one.
	 */
	void uploadRevision(UUID siteId, UUID revisionId, List<SiteFile> files);

	/**
	 * Creates the site's distribution if it is missing, points it at the spec's build and API, and
	 * once that change is deployed invalidates the cache for the spec's generation.
	 */
	SiteState ensureSite(SiteSpec spec);

	/**
	 * Disables the distribution, deletes it once disabled, then deletes every build of the site.
	 *
	 * @return true once nothing of the site is left; false to be called again
	 */
	boolean deleteSite(SiteSpec spec);
}
