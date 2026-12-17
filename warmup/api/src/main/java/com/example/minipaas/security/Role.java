package com.example.minipaas.security;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/**
 * What a member may do within their tenant (spec section 12). Each role includes the ones below
 * it.
 * <ul>
 *   <li>{@code viewer}: read services, revisions, deployments and configuration.</li>
 *   <li>{@code developer}: also register, deploy, roll back and change env vars and secrets.</li>
 *   <li>{@code admin}: also delete services.</li>
 * </ul>
 */
public enum Role {
	VIEWER,
	DEVELOPER,
	ADMIN;

	/** The Cognito group that grants this role, such as {@code developer}. */
	public String groupName() {
		return name().toLowerCase(Locale.ROOT);
	}

	/** {@code ROLE_X} for this role and every role below it. */
	public List<GrantedAuthority> authorities() {
		return java.util.Arrays.stream(values())
				.filter(role -> role.ordinal() <= ordinal())
				.<GrantedAuthority>map(role -> new SimpleGrantedAuthority("ROLE_" + role.name()))
				.toList();
	}

	static Optional<Role> fromGroup(String group) {
		for (Role role : values()) {
			if (role.groupName().equals(group)) {
				return Optional.of(role);
			}
		}
		return Optional.empty();
	}
}
