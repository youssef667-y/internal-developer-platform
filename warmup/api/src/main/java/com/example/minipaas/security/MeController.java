package com.example.minipaas.security;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Session")
public class MeController {

	private final AuthProperties properties;

	public MeController(AuthProperties properties) {
		this.properties = properties;
	}

	@Operation(summary = "Who the caller is: tenant and role, as the platform sees them")
	@GetMapping("/me")
	public MeResponse me(@AuthenticationPrincipal PlatformUser user) {
		return new MeResponse(user.username(), user.tenantId(), user.tenantName(),
				user.role() == null ? null : user.role().name(), user.canAct(),
				properties.mode().name().toLowerCase(java.util.Locale.ROOT));
	}

	/**
	 * @param canAct   false when the user belongs to no tenant, or several, or has no role
	 * @param authMode {@code cognito}, or {@code dev} when authentication is off
	 */
	public record MeResponse(String username, UUID tenantId, String tenantName, String role, boolean canAct,
			String authMode) {
	}
}
