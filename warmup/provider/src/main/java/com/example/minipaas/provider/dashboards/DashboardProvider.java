package com.example.minipaas.provider.dashboards;

import java.util.UUID;

/**
 * Per-service dashboards for tenants (Phase 2, observability). Each tenant has one folder that
 * only its own team can view; each service has one dashboard in it, made from a template.
 * Implementations are idempotent: calling them again converges on the same state.
 */
public interface DashboardProvider {

	/** Whether dashboards are managed at all; false when no Grafana is configured. */
	boolean enabled();

	/**
	 * Creates or updates the tenant's folder, team and folder permissions, and the service's
	 * dashboard in that folder.
	 */
	void ensureServiceDashboard(DashboardSpec spec);

	/** Deletes the service's dashboard; nothing happens if it is already gone. */
	void deleteServiceDashboard(UUID serviceId);

	/**
	 * Makes the Grafana user {@code login} a member of the tenant's team, and of no other
	 * tenant's team, so they see exactly their own team's dashboards.
	 *
	 * @return false when Grafana has no user with that login yet (they have never signed in)
	 */
	boolean grantTenantAccess(String tenantName, String login);

	record DashboardSpec(UUID tenantId, String tenantName, UUID serviceId, String serviceName) {
	}

	/** Grafana uids are at most 40 characters: a prefix and a UUID fit. */
	static String folderUid(UUID tenantId) {
		return "t-" + tenantId;
	}

	static String dashboardUid(UUID serviceId) {
		return "s-" + serviceId;
	}

	/** The same name as the tenant's Cognito group. */
	static String teamName(String tenantName) {
		return "tenant-" + tenantName;
	}

	DashboardProvider NONE = new DashboardProvider() {
		@Override
		public boolean enabled() {
			return false;
		}

		@Override
		public void ensureServiceDashboard(DashboardSpec spec) {
		}

		@Override
		public void deleteServiceDashboard(UUID serviceId) {
		}

		@Override
		public boolean grantTenantAccess(String tenantName, String login) {
			return false;
		}
	};
}
