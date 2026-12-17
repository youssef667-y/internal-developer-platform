package com.example.minipaas.provider.dashboards;

import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * In-memory dashboards for local runs and tests.
 */
public class FakeDashboardProvider implements DashboardProvider {

	private final Map<UUID, DashboardSpec> dashboards = new HashMap<>();
	private final Map<String, String> teamOfLogin = new HashMap<>();
	private final Set<String> knownLogins = new HashSet<>();
	private int failuresRemaining;

	@Override
	public boolean enabled() {
		return true;
	}

	@Override
	public synchronized void ensureServiceDashboard(DashboardSpec spec) {
		failIfInjected();
		dashboards.put(spec.serviceId(), spec);
	}

	@Override
	public synchronized void deleteServiceDashboard(UUID serviceId) {
		failIfInjected();
		dashboards.remove(serviceId);
	}

	@Override
	public synchronized boolean grantTenantAccess(String tenantName, String login) {
		failIfInjected();
		if (!knownLogins.contains(login)) {
			return false;
		}
		teamOfLogin.put(login, DashboardProvider.teamName(tenantName));
		return true;
	}

	public synchronized Optional<DashboardSpec> dashboard(UUID serviceId) {
		return Optional.ofNullable(dashboards.get(serviceId));
	}

	public synchronized Optional<String> team(String login) {
		return Optional.ofNullable(teamOfLogin.get(login));
	}

	/** Simulates a user who has signed in to Grafana once. */
	public synchronized void addGrafanaUser(String login) {
		knownLogins.add(login);
	}

	public synchronized void failNext() {
		failuresRemaining++;
	}

	private void failIfInjected() {
		if (failuresRemaining > 0) {
			failuresRemaining--;
			throw new ProviderFailure(ProviderOperation.DASHBOARDS);
		}
	}
}
