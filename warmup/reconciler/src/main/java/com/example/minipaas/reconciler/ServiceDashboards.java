package com.example.minipaas.reconciler;

import com.example.minipaas.domain.Tenant;
import com.example.minipaas.domain.TenantRepository;
import com.example.minipaas.provider.ServiceSpec;
import com.example.minipaas.provider.dashboards.DashboardProvider;
import com.example.minipaas.provider.dashboards.DashboardProvider.DashboardSpec;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Keeps each service's Grafana dashboard in step with the service. Dashboards are a convenience:
 * a Grafana outage is logged and counted ({@code dashboards_failures_total}) but never fails or
 * delays a deployment or a teardown. The next deployment of the service creates a missing
 * dashboard again.
 */
@Component
public class ServiceDashboards {

	private static final Logger log = LoggerFactory.getLogger(ServiceDashboards.class);

	private final DashboardProvider dashboards;
	private final TenantRepository tenants;
	private final MeterRegistry meters;

	public ServiceDashboards(DashboardProvider dashboards, TenantRepository tenants, MeterRegistry meters) {
		this.dashboards = dashboards;
		this.tenants = tenants;
		this.meters = meters;
	}

	void ensure(ServiceSpec spec) {
		if (!dashboards.enabled()) {
			return;
		}
		try {
			String tenantName = tenants.findById(spec.tenantId()).map(Tenant::getName)
					.orElse(spec.tenantId().toString());
			dashboards.ensureServiceDashboard(
					new DashboardSpec(spec.tenantId(), tenantName, spec.serviceId(), spec.name()));
		} catch (RuntimeException exception) {
			failed("ensure", spec, exception);
		}
	}

	void delete(ServiceSpec spec) {
		if (!dashboards.enabled()) {
			return;
		}
		try {
			dashboards.deleteServiceDashboard(spec.serviceId());
		} catch (RuntimeException exception) {
			failed("delete", spec, exception);
		}
	}

	private void failed(String operation, ServiceSpec spec, RuntimeException exception) {
		meters.counter("dashboards.failures", "operation", operation).increment();
		log.warn("Could not {} the dashboard of service {}: {}", operation, spec.serviceId(), exception.getMessage());
	}
}
