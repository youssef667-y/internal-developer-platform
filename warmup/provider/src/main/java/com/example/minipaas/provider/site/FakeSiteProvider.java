package com.example.minipaas.provider.site;

import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Static sites in memory, for local runs and tests. A switch to a new build is reported as
 * progressing for a configurable number of calls, like a CloudFront deployment, then deployed.
 */
public class FakeSiteProvider implements SiteProvider {

	private final Map<String, List<SiteFile>> builds = new ConcurrentHashMap<>();
	private final Map<UUID, Distribution> distributions = new ConcurrentHashMap<>();
	private final Set<UUID> deleted = ConcurrentHashMap.newKeySet();
	private volatile int deployObservations;
	private volatile ProviderOperation failing;

	/** How many {@link #ensureSite} calls report a change as progressing before it is deployed. */
	public void setDeployObservations(int deployObservations) {
		this.deployObservations = Math.max(0, deployObservations);
	}

	/** Makes every call of the operation fail, or none with null. */
	public void setFailing(ProviderOperation operation) {
		this.failing = operation;
	}

	@Override
	public void uploadRevision(UUID siteId, UUID revisionId, List<SiteFile> files) {
		failIfInjected(ProviderOperation.UPLOAD_SITE);
		builds.put(key(siteId, revisionId), List.copyOf(files));
	}

	@Override
	public SiteState ensureSite(SiteSpec spec) {
		failIfInjected(ProviderOperation.ENSURE_SITE);
		if (!builds.containsKey(key(spec.siteId(), spec.revisionId()))) {
			throw new ProviderFailure(ProviderOperation.ENSURE_SITE, "build " + spec.revisionId() + " was never uploaded");
		}
		Distribution distribution = distributions.computeIfAbsent(spec.siteId(), id -> new Distribution(
				"FAKE" + id.toString().replace("-", "").substring(0, 10).toUpperCase(),
				"d" + id.toString().replace("-", "").substring(0, 13) + ".cloudfront.fake"));
		synchronized (distribution) {
			if (!spec.revisionId().equals(distribution.servedRevision)
					|| !java.util.Objects.equals(spec.apiHost(), distribution.apiHost)
					|| spec.generation() != distribution.generation) {
				distribution.servedRevision = spec.revisionId();
				distribution.apiHost = spec.apiHost();
				distribution.generation = spec.generation();
				distribution.remainingObservations = deployObservations;
			}
			if (distribution.remainingObservations > 0) {
				distribution.remainingObservations--;
				return SiteState.progressing(distribution.id, distribution.domainName, "deploying");
			}
			return SiteState.deployed(distribution.id, distribution.domainName);
		}
	}

	@Override
	public boolean deleteSite(SiteSpec spec) {
		failIfInjected(ProviderOperation.DELETE_SITE);
		distributions.remove(spec.siteId());
		builds.keySet().removeIf(key -> key.startsWith(spec.siteId() + "/"));
		deleted.add(spec.siteId());
		return true;
	}

	/** The files of one uploaded build, if it exists. */
	public Optional<List<SiteFile>> build(UUID siteId, UUID revisionId) {
		return Optional.ofNullable(builds.get(key(siteId, revisionId)));
	}

	/** The build the site's distribution points at, if it has one. */
	public Optional<UUID> servedRevision(UUID siteId) {
		return Optional.ofNullable(distributions.get(siteId)).map(distribution -> distribution.servedRevision);
	}

	/** The API host the site's distribution sends {@code /api/*} to, if any. */
	public Optional<String> apiHost(UUID siteId) {
		return Optional.ofNullable(distributions.get(siteId)).map(distribution -> distribution.apiHost);
	}

	public boolean wasDeleted(UUID siteId) {
		return deleted.contains(siteId);
	}

	private void failIfInjected(ProviderOperation operation) {
		if (operation == failing) {
			throw new ProviderFailure(operation);
		}
	}

	private static String key(UUID siteId, UUID revisionId) {
		return siteId + "/" + revisionId;
	}

	private static final class Distribution {
		final String id;
		final String domainName;
		UUID servedRevision;
		String apiHost;
		long generation;
		int remainingObservations;

		Distribution(String id, String domainName) {
			this.id = id;
			this.domainName = domainName;
		}
	}
}
