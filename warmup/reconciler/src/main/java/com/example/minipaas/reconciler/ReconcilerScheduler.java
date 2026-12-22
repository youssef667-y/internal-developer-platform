package com.example.minipaas.reconciler;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs the reconciler: a fast loop for services whose desired state changed or whose rollout is
 * under way, and a slower full resync that also corrects drift. Both are safe to run on several
 * control plane instances at once, because every service is leased before it is touched.
 *
 * <p>Disabled with {@code reconciler.scheduling.enabled=false}, for tests that drive the
 * {@link ReconcilerEngine} themselves.
 */
@Component
@ConditionalOnProperty(name = "reconciler.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class ReconcilerScheduler {

	private final ReconcilerEngine engine;
	private final AddonReconcilerEngine addons;
	private final SiteReconcilerEngine sites;

	ReconcilerScheduler(ReconcilerEngine engine, AddonReconcilerEngine addons, SiteReconcilerEngine sites) {
		this.engine = engine;
		this.addons = addons;
		this.sites = sites;
	}

	@Scheduled(
			initialDelayString = "${reconciler.pending-interval:5s}",
			fixedDelayString = "${reconciler.pending-interval:5s}")
	void reconcilePending() {
		// Add-ons first: a database that just became available lets its services move this pass.
		addons.reconcilePending();
		engine.reconcilePending();
		// Sites after services: a site's API host is known once its service is routed.
		sites.reconcilePending();
		// Applications are finished once their sites are gone too.
		addons.finishDeletedApplications();
	}

	@Scheduled(
			initialDelayString = "${reconciler.resync-interval:60s}",
			fixedDelayString = "${reconciler.resync-interval:60s}")
	void resync() {
		addons.resyncAll();
		engine.resyncAll();
		sites.resyncAll();
	}
}
