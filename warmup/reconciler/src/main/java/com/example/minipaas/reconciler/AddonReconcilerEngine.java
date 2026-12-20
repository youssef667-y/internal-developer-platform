package com.example.minipaas.reconciler;

import com.example.minipaas.domain.Addon;
import com.example.minipaas.domain.AddonRepository;
import com.example.minipaas.domain.AddonStatus;
import com.example.minipaas.domain.Application;
import com.example.minipaas.domain.ApplicationRepository;
import com.example.minipaas.domain.AuditEvent;
import com.example.minipaas.domain.AuditEventRepository;
import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.database.DatabaseProvider;
import com.example.minipaas.provider.database.DatabaseSpec;
import com.example.minipaas.provider.database.DatabaseState;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
 * Converges add-ons through a {@link DatabaseProvider} (ADR 0021), with the same claim, work and
 * record steps, lease fencing and backoff as {@link ReconcilerEngine} (ADR 0014).
 *
 * <ul>
 *   <li>A new add-on is {@code CREATING} until the provider reports it available; RDS takes
 *       minutes, so it is looked at again every {@code reconciler.addon-check-interval}.</li>
 *   <li>Once it has been available, a missing instance is lost data: it is reported
 *       ({@code DEGRADED}) and never recreated empty.</li>
 *   <li>Deletion waits until no live service needs the add-on, then deletes it with the final
 *       snapshot named when the deletion was requested.</li>
 * </ul>
 *
 * <p>It also finishes the deletion of applications whose components are all gone.
 */
@org.springframework.stereotype.Service
public class AddonReconcilerEngine {

	private static final Logger log = LoggerFactory.getLogger(AddonReconcilerEngine.class);

	static final Duration LEASE_DURATION = Duration.ofSeconds(60);
	private static final Backoff BACKOFF = new Backoff(Duration.ofSeconds(5), Duration.ofMinutes(5));
	private static final int MAX_ADDONS_PER_PASS = 100;
	private static final int MAX_RECORD_ATTEMPTS = 3;
	static final String LOST_INSTANCE = "The database instance no longer exists. It is not recreated empty, "
			+ "which would hide the loss of its data: restore it from a snapshot.";

	enum Mode {
		/** Create what is missing, or check that it still exists. */
		ENSURE,
		/** Being deleted and nothing needs it any more: delete it with a final snapshot. */
		TEARDOWN,
		/** Being deleted, but a live service still needs it: wait for that service to go. */
		WAIT_FOR_DEPENDENTS
	}

	private final AddonRepository addonRepository;
	private final ApplicationRepository applicationRepository;
	private final DatabaseProvider databaseProvider;
	private final AuditEventRepository auditEvents;
	private final TransactionTemplate transactions;
	private final Clock clock;
	private final MeterRegistry meters;
	private final Duration checkInterval;

	@Autowired
	public AddonReconcilerEngine(
			AddonRepository addonRepository,
			ApplicationRepository applicationRepository,
			DatabaseProvider databaseProvider,
			AuditEventRepository auditEvents,
			PlatformTransactionManager transactionManager,
			MeterRegistry meters,
			@Value("${reconciler.addon-check-interval:30s}") Duration checkInterval) {
		this(addonRepository, applicationRepository, databaseProvider, auditEvents, transactionManager,
				Clock.systemUTC(), meters, checkInterval);
	}

	AddonReconcilerEngine(
			AddonRepository addonRepository,
			ApplicationRepository applicationRepository,
			DatabaseProvider databaseProvider,
			AuditEventRepository auditEvents,
			PlatformTransactionManager transactionManager,
			Clock clock,
			MeterRegistry meters,
			Duration checkInterval) {
		this.addonRepository = addonRepository;
		this.applicationRepository = applicationRepository;
		this.databaseProvider = databaseProvider;
		this.auditEvents = auditEvents;
		this.transactions = new TransactionTemplate(transactionManager);
		this.clock = clock;
		this.meters = meters;
		this.checkInterval = checkInterval;
	}

	/** Add-ons being created, retried or deleted. */
	public int reconcilePending() {
		int reconciled = timePass("addon-pending", () -> reconcileEach(
				addonRepository.findIdsNeedingReconcile(clock.instant(), MAX_ADDONS_PER_PASS)));
		finishDeletedApplications();
		return reconciled;
	}

	/** Every live add-on: notices instances that disappeared. */
	public int resyncAll() {
		return timePass("addon-resync", () -> reconcileEach(
				addonRepository.findIdsDueForResync(clock.instant(), MAX_ADDONS_PER_PASS)));
	}

	/**
	 * Reconciles one add-on if its lease can be taken.
	 *
	 * @return false when the add-on is deleted, leased by another reconciler, or waiting
	 */
	public boolean reconcile(UUID addonId) {
		UUID leaseToken = transactions.execute(status -> claim(addonId));
		if (leaseToken == null) {
			return false;
		}
		Lease lease = new Lease(addonId, leaseToken);
		Work work = null;
		Outcome outcome = null;
		RuntimeException failure = null;
		long started = System.nanoTime();
		try {
			work = transactions.execute(status -> prepare(addonId));
			outcome = converge(work, lease);
		} catch (LeaseLostException lost) {
			log.warn("Lease on add-on {} was taken over by another reconciler; discarding this result", addonId);
			return true;
		} catch (RuntimeException exception) {
			failure = exception;
		}
		Timer.builder("reconciler.addon.reconcile")
				.description("Reconciling one add-on with the database provider")
				.tag("mode", work == null ? "unknown" : work.mode().name().toLowerCase(Locale.ROOT))
				.tag("result", failure == null ? "success" : "failure")
				.register(meters)
				.record(Duration.ofNanos(System.nanoTime() - started));
		recordWithRetry(addonId, leaseToken, work, outcome, failure);
		return true;
	}

	/**
	 * Marks deleted the applications being deleted whose services and add-ons are all gone.
	 */
	public void finishDeletedApplications() {
		for (UUID applicationId : applicationRepository.findIdsOfEmptyDeletingApplications()) {
			try {
				transactions.executeWithoutResult(status -> applicationRepository.findById(applicationId)
						.ifPresent(application -> {
							application.markDeleted();
							applicationRepository.flush();
							auditEvents.save(AuditEvent.ofApplication(clock.instant(), application.getTenantId(),
									AuditEvent.RECONCILER, "application.deleted", application.getId(), null,
									Map.of("name", application.getName())));
							log.info("Application {} deleted", applicationId);
						}));
			} catch (OptimisticLockingFailureException conflict) {
				log.debug("Application {} changed while it was marked deleted; retried next pass", applicationId);
			}
		}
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

	private int reconcileEach(List<UUID> addonIds) {
		int reconciled = 0;
		for (UUID addonId : addonIds) {
			try {
				if (reconcile(addonId)) {
					reconciled++;
				}
			} catch (RuntimeException exception) {
				log.error("Reconciler could not process add-on {}", addonId, exception);
			}
		}
		return reconciled;
	}

	private UUID claim(UUID addonId) {
		Instant now = clock.instant();
		UUID leaseToken = UUID.randomUUID();
		return addonRepository.claimLease(addonId, leaseToken, now, now.plus(LEASE_DURATION)) == 1 ? leaseToken : null;
	}

	private Work prepare(UUID addonId) {
		Addon addon = addonRepository.findById(addonId)
				.orElseThrow(() -> new IllegalStateException("Claimed add-on no longer exists"));
		DatabaseSpec spec = new DatabaseSpec(addon.getId(), addon.getTenantId(), addon.getApplicationId(),
				addon.getName(), addon.resourceName(), addon.getPlan());
		if (addon.getStatus() == AddonStatus.DELETING) {
			List<UUID> dependents = addonRepository.findLiveDependentServiceIds(addonId);
			return dependents.isEmpty()
					? new Work(Mode.TEARDOWN, spec, false, addon.getFinalSnapshotName())
					: new Work(Mode.WAIT_FOR_DEPENDENTS, spec, false, addon.getFinalSnapshotName());
		}
		return new Work(Mode.ENSURE, spec, !addon.wasAvailable(), null);
	}

	private Outcome converge(Work work, Lease lease) {
		return switch (work.mode()) {
			case WAIT_FOR_DEPENDENTS -> new Outcome(null, false);
			case TEARDOWN -> {
				renew(lease);
				yield new Outcome(null, databaseProvider.deleteDatabase(work.spec(), work.finalSnapshotName()));
			}
			case ENSURE -> {
				renew(lease);
				yield new Outcome(databaseProvider.ensureDatabase(work.spec(), work.createInstance()), false);
			}
		};
	}

	private void renew(Lease lease) {
		Instant expiresAt = clock.instant().plus(LEASE_DURATION);
		Integer renewed = transactions.execute(
				status -> addonRepository.renewLease(lease.addonId(), lease.token(), expiresAt));
		if (renewed == null || renewed != 1) {
			throw new LeaseLostException();
		}
	}

	private void recordWithRetry(UUID addonId, UUID leaseToken, Work work, Outcome outcome, RuntimeException failure) {
		for (int attempt = 1; attempt <= MAX_RECORD_ATTEMPTS; attempt++) {
			try {
				transactions.executeWithoutResult(status -> {
					record(addonId, leaseToken, work, outcome, failure);
					addonRepository.flush();
				});
				return;
			} catch (OptimisticLockingFailureException conflict) {
				log.debug("Add-on {} changed while its result was recorded (attempt {})", addonId, attempt);
			}
		}
		log.warn("Could not record the reconcile result for add-on {}; it is retried when the lease expires", addonId);
	}

	private void record(UUID addonId, UUID leaseToken, Work work, Outcome outcome, RuntimeException failure) {
		if (failure != null) {
			int attempt = addonRepository.findReconcileAttempts(addonId) + 1;
			Instant retryAt = clock.instant().plus(BACKOFF.delayFor(attempt));
			if (addonRepository.releaseLeaseWithBackoff(addonId, leaseToken, retryAt) != 1) {
				return;
			}
			String error = failure.getMessage() == null || failure.getMessage().isBlank()
					? failure.getClass().getSimpleName() : failure.getMessage();
			log.warn("Reconciling add-on {} failed: {}", addonId, error);
			if (failure instanceof ProviderFailure providerFailure) {
				meters.counter("provider.failures",
						"operation", providerFailure.operation() == null ? "unknown" : providerFailure.operation().name(),
						"throttled", String.valueOf(ReconcilerEngine.isThrottling(error))).increment();
			} else {
				meters.counter("reconciler.errors", "exception", failure.getClass().getSimpleName()).increment();
			}
			addonRepository.findById(addonId).ifPresent(addon -> addon.markDegraded(error));
			return;
		}

		boolean waiting = switch (work.mode()) {
			case WAIT_FOR_DEPENDENTS -> true;
			case TEARDOWN -> !outcome.teardownComplete();
			// Not only while creating: a failed or missing instance is looked at again at the same
			// pace, not on every pending pass.
			case ENSURE -> outcome.state().status() != DatabaseState.Status.AVAILABLE;
		};
		int released = waiting
				? addonRepository.releaseLeaseUntil(addonId, leaseToken, clock.instant().plus(checkInterval))
				: addonRepository.releaseLease(addonId, leaseToken);
		if (released != 1) {
			log.warn("Lease on add-on {} was taken over by another reconciler; discarding this result", addonId);
			return;
		}
		Addon addon = addonRepository.findById(addonId)
				.orElseThrow(() -> new IllegalStateException("Reconciled add-on no longer exists"));
		apply(addon, work, outcome);
	}

	private void apply(Addon addon, Work work, Outcome outcome) {
		switch (work.mode()) {
			case WAIT_FOR_DEPENDENTS -> {
				// Nothing to record: the services that need it are being torn down.
			}
			case TEARDOWN -> {
				if (outcome.teardownComplete()) {
					addon.markDeleted();
					audit(addon, "addon.deleted", Map.of("name", addon.getName(),
							"finalSnapshot", addon.getFinalSnapshotName()));
					log.info("Add-on {} deleted, final snapshot {}", addon.getId(), addon.getFinalSnapshotName());
				}
			}
			case ENSURE -> {
				DatabaseState state = outcome.state();
				switch (state.status()) {
					case AVAILABLE -> {
						boolean first = !addon.wasAvailable();
						addon.markAvailable(state.endpoint(), state.connectionSecretRef(),
								state.clientSecurityGroupRef(), clock.instant());
						if (first && addon.getStatus() == AddonStatus.AVAILABLE) {
							audit(addon, "addon.available", Map.of("name", addon.getName()));
							log.info("Add-on {} is available", addon.getId());
						}
					}
					case CREATING -> addon.markCreating();
					case ABSENT -> {
						if (addon.getStatus() != AddonStatus.DEGRADED || !LOST_INSTANCE.equals(addon.getLastError())) {
							audit(addon, "addon.lost", Map.of("name", addon.getName()));
							log.error("The instance of add-on {} disappeared", addon.getId());
						}
						addon.markDegraded(LOST_INSTANCE);
					}
					case FAILED -> addon.markDegraded("The database instance failed: "
							+ (state.message() == null ? "no reason given" : state.message()));
					case DELETING -> addon.markDegraded("The database instance is being deleted outside the platform");
				}
			}
		}
	}

	private void audit(Addon addon, String action, Map<String, ?> details) {
		auditEvents.save(AuditEvent.ofApplication(clock.instant(), addon.getTenantId(), AuditEvent.RECONCILER, action,
				addon.getApplicationId(), addon.getId(), details));
	}

	/** Read in the prepare transaction. */
	record Work(Mode mode, DatabaseSpec spec, boolean createInstance, String finalSnapshotName) {
	}

	record Outcome(DatabaseState state, boolean teardownComplete) {
	}

	private record Lease(UUID addonId, UUID token) {
	}

	private static final class LeaseLostException extends RuntimeException {

		LeaseLostException() {
			super(null, null, false, false);
		}
	}
}
