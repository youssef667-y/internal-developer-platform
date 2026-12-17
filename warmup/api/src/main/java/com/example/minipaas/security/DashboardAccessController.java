package com.example.minipaas.security;

import com.example.minipaas.provider.dashboards.DashboardProvider;
import com.example.minipaas.web.ApiError;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Lets a signed-in user see their team's dashboards in Grafana. Grafana's open-source edition
 * cannot map Cognito groups to Grafana teams by itself, so the control plane, which knows the
 * user's tenant from their token, puts their Grafana user into that tenant's team (and takes them
 * out of any other tenant's team). Cognito stays the only place where membership is managed.
 */
@RestController
@Tag(name = "Session")
public class DashboardAccessController {

	private final DashboardProvider dashboards;

	public DashboardAccessController(DashboardProvider dashboards) {
		this.dashboards = dashboards;
	}

	@Operation(summary = "Give the caller's Grafana user view access to their team's dashboards")
	@PostMapping("/me/dashboards-access")
	public ResponseEntity<?> grant(@AuthenticationPrincipal PlatformUser user) {
		if (!dashboards.enabled()) {
			return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of("DASHBOARDS_NOT_CONFIGURED",
					"This platform has no Grafana configured"));
		}
		if (!dashboards.grantTenantAccess(user.tenantName(), user.username())) {
			return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of("GRAFANA_USER_NOT_FOUND",
					"Sign in to Grafana once with your platform account, then try again"));
		}
		return ResponseEntity.ok(new DashboardAccess(DashboardProvider.teamName(user.tenantName())));
	}

	public record DashboardAccess(String team) {
	}
}
