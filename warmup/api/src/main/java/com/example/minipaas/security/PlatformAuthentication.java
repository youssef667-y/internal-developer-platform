package com.example.minipaas.security;

import org.springframework.security.authentication.AbstractAuthenticationToken;

/**
 * An authenticated request: who made it, and the authorities their role grants. A user without a
 * tenant or role is authenticated but has no authorities, so every protected endpoint answers 403.
 */
public class PlatformAuthentication extends AbstractAuthenticationToken {

	private final PlatformUser user;
	private final Object credentials;

	public PlatformAuthentication(PlatformUser user, Object credentials) {
		super(user.canAct() ? user.role().authorities() : java.util.List.of());
		this.user = user;
		this.credentials = credentials;
		setAuthenticated(true);
	}

	@Override
	public PlatformUser getPrincipal() {
		return user;
	}

	@Override
	public Object getCredentials() {
		return credentials;
	}

	@Override
	public String getName() {
		return user.username();
	}
}
