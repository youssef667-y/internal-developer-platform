package com.example.minipaas.security;

import com.example.minipaas.service.CurrentTenant;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The tenant of the signed-in user. The API scopes every service lookup to it (see
 * {@code ServiceLookup}), which is what keeps tenants apart.
 */
class SecurityCurrentTenant implements CurrentTenant {

	@Override
	public UUID id() {
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		if (authentication instanceof PlatformAuthentication platform && platform.getPrincipal().tenantId() != null) {
			return platform.getPrincipal().tenantId();
		}
		throw new AccessDeniedException("The request does not act for a tenant");
	}
}
