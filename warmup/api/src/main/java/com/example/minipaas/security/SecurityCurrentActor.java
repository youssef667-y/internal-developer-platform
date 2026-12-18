package com.example.minipaas.security;

import com.example.minipaas.service.CurrentActor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The signed-in user's name (Cognito user name), falling back to the token subject.
 */
class SecurityCurrentActor implements CurrentActor {

	@Override
	public String name() {
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		if (authentication instanceof PlatformAuthentication platform) {
			PlatformUser user = platform.getPrincipal();
			return user.username() != null && !user.username().isBlank() ? user.username() : user.subject();
		}
		return "unknown";
	}
}
