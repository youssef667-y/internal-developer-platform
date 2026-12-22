package com.example.minipaas.reconciler;

import com.example.minipaas.domain.AuditEvent;
import com.example.minipaas.domain.AuditEventRepository;
import com.example.minipaas.domain.Service;
import com.example.minipaas.domain.ServiceRepository;
import com.example.minipaas.domain.ServiceStatus;
import com.example.minipaas.domain.Site;
import com.example.minipaas.domain.SiteRepository;
import com.example.minipaas.domain.SiteRevision;
import com.example.minipaas.domain.SiteRevisionRepository;
import com.example.minipaas.domain.SiteStatus;
import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.site.SiteProvider;
import com.example.minipaas.provider.site.SiteSpec;
import com.example.minipaas.provider.site.SiteState;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Converges static sites through a {@link SiteProvider} (ADR 0024), with the same claim, work and
 * record steps, lease fencing and backoff as {@link AddonReconcilerEngine} (ADR 0014).
 *
 * <ul>
 *   <li>A site is {@code CREATING} or {@code DEPLOYING} until the provider reports the desired
 *       build deployed and the cache invalidated; CloudFront takes minutes, so the site is looked
 *       at again every {@code reconciler.site-check-interval}.</li>
 *   <li>The generation the work was prepared for is what gets recorded as rolled out, so a deploy
 *       that arrives meanwhile is never reported live too early.</li>
 *   <li>A failure leaves the live build served and is retried with backoff.</li>
 *   <li>Deletion disables the distribution, deletes it, then the builds.</li>
 * </ul>
 */
@org.springframework.stereotype.Service
public class SiteReconcilerEngine {

	private static final Logger log = LoggerFactory.getLogger(SiteReconcilerEngine.class);

	static final Duration LEASE_DURATION = Duration.ofSeconds(60);
	private static final Backoff BACKOFF = new Backoff(Duration.ofSeconds(5), Duration.ofMinutes(5));
	private static final int MAX_SITES_PER_PASS = 100;
	private static final int MAX_RECORD_ATTEMPTS = 3;

	enum Mode {
		/** Create the distribution if missing and point it at the desired build. */
		ENSURE,
		/** Being deleted: disable, delete, remove the builds. */
		TEARDOWN
	}

	private final SiteRepository siteRepository;
	private final SiteRevisionRepository revisionRepository;
	private final ServiceRepository serviceRepository;
	private final SiteProvider siteProvider;
	private final AuditEventRepository auditEvents;
	private final TransactionTemplate transactions;
	private final Clock clock;
	private final MeterRegistry meters;
	private final Duration checkInterval;

	@Autowired
	public SiteReconcilerEngine(
			SiteRepository siteRepository,
			SiteRevisionRepository revisionRepository,
			ServiceRepository serviceRepository,
			SiteProvider siteProvider,
			AuditEventRepository auditEvents,
			PlatformTransactionManager transactionManager,
			MeterRegistry meters,
			@Value("${reconciler.site-check-interval:15s}") Duration checkInterval) {
		this(siteRepository, revisionRepository, serviceRepository, siteProvider, auditEvents, transactionManager,
				Clock.systemUTC(), meters, checkInterval);
	}

	SiteReconcilerEngine(
			SiteRepository siteRepository,
			SiteRevisionRepository revisionRepository,
			ServiceRepository serviceRepository,
			SiteProvider siteProvider,
			AuditEventRepository auditEvents,
			PlatformTransactionManager transactionManager,
			Clock clock,
			MeterRegistry meters,
			Duration checkInterval) {
		this.siteRepository = siteRepository;
		this.revisionRepository = revisionRepository;
		this.serviceRepository = serviceRepository;
		this.siteProvider = siteProvider;
		this.auditEvents = auditEvents;
		this.transactions = new TransactionTemplate(transactionManager);
		this.clock = clock;
		this.meters = meters;
		this.checkInterval = checkInterval;
	}

	/** Sites being created, switched, retried or deleted. */
	public int reconcilePending() {
		return timePass("site-pending", () -> reconcileEach(
				siteRepository.findIdsNeedingReconcile(clock.instant(), MAX_SITES_PER_PASS)));
	}

	/** Every live site: notices distributions changed or deleted outside the platform. */
	public int resyncAll() {
		return timePass("site-resync", () -> reconcileEach(
				siteRepository.findIdsDueForResync(clock.instant(), MAX_SITES_PER_PASS)));
	}

	/**
	 * Reconciles one site if its lease can be taken.
	 *
	 * @return false when the site is deleted, leased by another reconciler, or waiting
	 */
	public boolean reconcile(UUID siteId) {
		UUID leaseToken = transactions.execute(status -> claim(siteId));
		if (leaseToken == null) {
			return false;
		}
		Work work = null;
		Outcome outcome = null;
		RuntimeException failure = null;
		long started = System.nanoTime();
		try {
			work = transactions.execute(status -> prepare(siteId));
			outcome = converge(work, new Lease(siteId, leaseToken));
		} catch (LeaseLostException lost) {
			log.warn("Lease on site {} was taken over by another reconciler; discarding this result", siteId);
			return true;
		} catch (RuntimeException exception) {
			failure = exception;
		}
		Timer.builder("reconciler.site.reconcile")
				.description("Reconciling one static site with the site provider")
				.tag("mode", work == null ? "unknown" : work.mode().name().toLowerCase(Locale.ROOT))
				.tag("result", failure == null ? "success" : "failure")
				.register(meters)
				.record(Duration.ofNanos(System.nanoTime() - started));
		recordWithRetry(siteId, leaseToken, work, outcome, failure);
		return true;
	}

	private int timePass(String loop, Supplier<Integer> pass) {
		Integer reconciled = Timer.builder("reconciler.pass")
				.description("One pass of a reconciler loop")
				.tag("loop", loop)
				.register(meters)
				.record(pass);
		meters.counter("reconciler.services.reconciled", "loop", loop).increment(reconciled);
		return reconciled;
	}

	private int reconcileEach(List<UUID> siteIds) {
		int reconciled = 0;
		for (UUID siteId : siteIds) {
			try {
				if (reconcile(siteId)) {
					reconciled++;
				}
			} catch (RuntimeException exception) {
				log.error("Reconciler could not process site {}", siteId, exception);
			}
		}
		return reconciled;
	}

	private UUID claim(UUID siteId) {
		Instant now = clock.instant();
		UUID leaseToken = UUID.randomUUID();
		return siteRepository.claimLease(siteId, leaseToken, now, now.plus(LEASE_DURATION)) == 1 ? leaseToken : null;
	}

	private Work prepare(UUID siteId) {
		Site site = siteRepository.findById(siteId)
				.orElseThrow(() -> new IllegalStateException("Claimed site no longer exists"));
		SiteSpec spec = new SiteSpec(site.getId(), site.getTenantId(), site.getApplicationId(), site.getName(),
				site.getDesiredRevisionId(), site.getGeneration(), apiHost(site), site.getDistributionId());
		if (site.getStatus() == SiteStatus.DELETING) {
			return new Work(Mode.TEARDOWN, spec, 0);
		}
		if (site.getDesiredRevisionId() == null) {
			throw new IllegalStateException("site " + siteId + " has no build to serve");
		}
		int number = revisionRepository.findById(site.getDesiredRevisionId()).map(SiteRevision::getNumber).orElse(0);
		return new Work(Mode.ENSURE, spec, number);
	}

	/**
	 * The host of the web service {@code /api/*} goes to, once it is routed: until then, and once
	 * it is deleted, the site is served without an API.
	 */
	private String apiHost(Site site) {
		if (site.getApiServiceId() == null) {
			return null;
		}
		return serviceRepository.findById(site.getApiServiceId())
				.filter(service -> service.getStatus() != ServiceStatus.DELETED)
				.map(Service::getUrl)
				.filter(url -> url != null && !url.isBlank())
				.map(url -> URI.create(url).getHost())
				.orElse(null);
	}

	private Outcome converge(Work work, Lease lease) {
		renew(lease);
		return switch (work.mode()) {
			case TEARDOWN -> new Outcome(null, siteProvider.deleteSite(work.spec()));
			case ENSURE -> new Outcome(siteProvider.ensureSite(work.spec()), false);
		};
	}

	private void renew(Lease lease) {
		Instant expiresAt = clock.instant().plus(LEASE_DURATION);
		Integer renewed = transactions.execute(
				status -> siteRepository.renewLease(lease.siteId(), lease.token(), expiresAt));
		if (renewed == null || renewed != 1) {
			throw new LeaseLostException();
		}
	}

	private void recordWithRetry(UUID siteId, UUID leaseToken, Work work, Outcome outcome, RuntimeException failure) {
		for (int attempt = 1; attempt <= MAX_RECORD_ATTEMPTS; attempt++) {
			try {
				transactions.executeWithoutResult(status -> {
					record(siteId, leaseToken, work, outcome, failure);
					siteRepository.flush();
				});
				return;
			} catch (OptimisticLockingFailureException conflict) {
				log.debug("Site {} changed while its result was recorded (attempt {})", siteId, attempt);
			}
		}
		log.warn("Could not record the reconcile result for site {}; it is retried when the lease expires", siteId);
	}

	private void record(UUID siteId, UUID leaseToken, Work work, Outcome outcome, RuntimeException failure) {
		if (failure != null) {
			int attempt = siteRepository.findReconcileAttempts(siteId) + 1;
			Instant retryAt = clock.instant().plus(BACKOFF.delayFor(attempt));
			if (siteRepository.releaseLeaseWithBackoff(siteId, leaseToken, retryAt) != 1) {
				return;
			}
			String error = failure.getMessage() == null || failure.getMessage().isBlank()
					? failure.getClass().getSimpleName() : failure.getMessage();
			log.warn("Reconciling site {} failed: {}", siteId, error);
			if (failure instanceof ProviderFailure providerFailure) {
				meters.counter("provider.failures",
						"operation", providerFailure.operation() == null ? "unknown" : providerFailure.operation().name(),
						"throttled", String.valueOf(ReconcilerEngine.isThrottling(error))).increment();
			} else {
				meters.counter("reconciler.errors", "exception", failure.getClass().getSimpleName()).increment();
			}
			siteRepository.findById(siteId).ifPresent(site -> site.markDegraded(error));
			return;
		}

		boolean waiting = switch (work.mode()) {
			case TEARDOWN -> !outcome.teardownComplete();
			case ENSURE -> outcome.state().status() != SiteState.Status.DEPLOYED;
		};
		int released = waiting
				? siteRepository.releaseLeaseUntil(siteId, leaseToken, clock.instant().plus(checkInterval))
				: siteRepository.releaseLease(siteId, leaseToken);
		if (released != 1) {
			log.warn("Lease on site {} was taken over by another reconciler; discarding this result", siteId);
			return;
		}
		Site site = siteRepository.findById(siteId)
				.orElseThrow(() -> new IllegalStateException("Reconciled site no longer exists"));
		apply(site, work, outcome);
	}

	private void apply(Site site, Work work, Outcome outcome) {
		switch (work.mode()) {
			case TEARDOWN -> {
				if (outcome.teardownComplete()) {
					site.markDeleted();
					audit(site, "site.deleted", Map.of("name", site.getName()));
					log.info("Site {} deleted", site.getId());
				}
			}
			case ENSURE -> {
				SiteState state = outcome.state();
				if (state.status() == SiteState.Status.DEPLOYED) {
					boolean wasLive = site.isLive() && work.spec().revisionId().equals(site.getLiveRevisionId());
					site.markLive(work.spec().generation(), work.spec().revisionId(), state.distributionId(),
							state.domainName());
					if (!wasLive && site.isLive()) {
						Map<String, Object> details = new LinkedHashMap<>();
						details.put("name", site.getName());
						details.put("revision", work.revisionNumber());
						details.put("url", "https://" + state.domainName());
						audit(site, "site.live", details);
						log.info("Site {} serves revision {}", site.getId(), work.revisionNumber());
					}
				} else {
					site.markProgressing(state.distributionId(), state.domainName());
				}
			}
		}
	}

	private void audit(Site site, String action, Map<String, ?> details) {
		auditEvents.save(AuditEvent.ofSite(clock.instant(), site.getTenantId(), AuditEvent.RECONCILER, action,
				site.getApplicationId(), site.getId(), details));
	}

	/** Read in the prepare transaction. */
	record Work(Mode mode, SiteSpec spec, int revisionNumber) {
	}

	record Outcome(SiteState state, boolean teardownComplete) {
	}

	private record Lease(UUID siteId, UUID token) {
	}

	private static final class LeaseLostException extends RuntimeException {

		LeaseLostException() {
			super(null, null, false, false);
		}
	}
}
