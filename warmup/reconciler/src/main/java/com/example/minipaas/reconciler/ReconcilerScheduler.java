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

	ReconcilerScheduler(ReconcilerEngine engine) {
		this.engine = engine;
	}

	@Scheduled(
			initialDelayString = "${reconciler.pending-interval:5s}",
			fixedDelayString = "${reconciler.pending-interval:5s}")
	void reconcilePending() {
		engine.reconcilePending();
	}

	@Scheduled(
			initialDelayString = "${reconciler.resync-interval:60s}",
			fixedDelayString = "${reconciler.resync-interval:60s}")
	void resync() {
		engine.resyncAll();
	}
}
