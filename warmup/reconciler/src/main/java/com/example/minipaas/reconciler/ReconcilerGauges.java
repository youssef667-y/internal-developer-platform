package com.example.minipaas.reconciler;

import com.example.minipaas.domain.DeploymentRepository;
import com.example.minipaas.domain.DeploymentStatus;
import com.example.minipaas.domain.ServiceRepository;
import com.example.minipaas.domain.ServiceStatus;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Gauges read from the database: how much work the reconciler has and whether it is stuck. They are
 * refreshed on a timer rather than on every scrape, so a busy Prometheus cannot load the database.
 * Each control plane instance reports the same values; dashboards take {@code max} over instances.
 */
@Component
public class ReconcilerGauges {

	/** A rollout still under way after this long is reported as stalled. */
	static final Duration STALLED_AFTER = Duration.ofMinutes(15);

	private final ServiceRepository services;
	private final DeploymentRepository deployments;
	private final Clock clock;
	private final AtomicLong queueDepth = new AtomicLong();
	private final AtomicLong stalledDeployments = new AtomicLong();
	private final AtomicLong backingOff = new AtomicLong();
	private final MultiGauge servicesByStatus;
	private final MultiGauge desiredReplicas;
	private final MultiGauge runningReplicas;
	private final MultiGauge desiredRevision;
	private final MultiGauge liveRevision;

	@Autowired
	public ReconcilerGauges(ServiceRepository services, DeploymentRepository deployments, MeterRegistry meters) {
		this(services, deployments, meters, Clock.systemUTC());
	}

	ReconcilerGauges(ServiceRepository services, DeploymentRepository deployments, MeterRegistry meters, Clock clock) {
		this.services = services;
		this.deployments = deployments;
		this.clock = clock;
		Gauge.builder("reconciler.queue.depth", queueDepth, AtomicLong::get)
				.description("Services whose desired state is not reached yet")
				.register(meters);
		Gauge.builder("reconciler.deployments.stalled", stalledDeployments, AtomicLong::get)
				.description("Deployments still under way after " + STALLED_AFTER.toMinutes() + " minutes")
				.register(meters);
		Gauge.builder("reconciler.services.backing.off", backingOff, AtomicLong::get)
				.description("Services held back after failed reconciles")
				.register(meters);
		servicesByStatus = MultiGauge.builder("platform.services")
				.description("Services per status")
				.register(meters);
		// Per service, for the tenants' dashboards: running against desired tasks, and the revision
		// numbers, whose changes mark deployments on the graphs.
		desiredReplicas = MultiGauge.builder("platform.service.replicas.desired").register(meters);
		runningReplicas = MultiGauge.builder("platform.service.replicas.running").register(meters);
		desiredRevision = MultiGauge.builder("platform.service.revision.desired").register(meters);
		liveRevision = MultiGauge.builder("platform.service.revision.live").register(meters);
	}

	@Scheduled(initialDelay = 0, fixedDelayString = "${metrics.gauges.refresh-interval:15s}")
	public void refresh() {
		queueDepth.set(services.countWaitingForReconcile());
		backingOff.set(services.countBackingOff(clock.instant()));
		stalledDeployments.set(deployments.countByStatusInAndCreatedAtBefore(
				List.of(DeploymentStatus.PENDING, DeploymentStatus.IN_PROGRESS), clock.instant().minus(STALLED_AFTER)));

		Map<ServiceStatus, Long> counts = new EnumMap<>(ServiceStatus.class);
		for (ServiceStatus status : ServiceStatus.values()) {
			counts.put(status, 0L);
		}
		for (Object[] row : services.countByStatus()) {
			counts.put((ServiceStatus) row[0], ((Number) row[1]).longValue());
		}
		servicesByStatus.register(counts.entrySet().stream()
				.map(entry -> MultiGauge.Row.of(Tags.of("status", entry.getKey().name().toLowerCase(Locale.ROOT)), entry.getValue()))
				.toList(), true);

		List<Object[]> rows = services.findServiceGaugeRows();
		desiredReplicas.register(perService(rows, 3), true);
		runningReplicas.register(perService(rows, 4), true);
		desiredRevision.register(perService(rows, 5), true);
		liveRevision.register(perService(rows, 6), true);
	}

	private static List<MultiGauge.Row<?>> perService(List<Object[]> rows, int column) {
		return rows.stream()
				.filter(row -> row[column] != null)
				.<MultiGauge.Row<?>>map(row -> MultiGauge.Row.of(Tags.of(
								"service_id", row[0].toString(),
								"tenant_id", row[1].toString(),
								"service_name", row[2].toString()),
						((Number) row[column]).doubleValue()))
				.toList();
	}
}
