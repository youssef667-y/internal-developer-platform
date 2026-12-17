package com.example.minipaas.security;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;

/**
 * Turns a validated Cognito access token into a {@link PlatformAuthentication}.
 *
 * <p>Everything comes from the token's {@code cognito:groups} claim, which only user pool
 * administrators can change:
 * <ul>
 *   <li>the role is the highest of the groups {@code viewer}, {@code developer}, {@code admin};</li>
 *   <li>the tenant is the group {@code tenant-<name>}. A user must belong to exactly one tenant;
 *       with none, or several, the user is signed in but may do nothing.</li>
 * </ul>
 */
public class CognitoAccessTokens implements Converter<Jwt, AbstractAuthenticationToken> {

	static final String GROUPS_CLAIM = "cognito:groups";
	static final String TENANT_GROUP_PREFIX = "tenant-";
	private static final Pattern TENANT_NAME = Pattern.compile("[a-z0-9]([a-z0-9-]{0,48}[a-z0-9])?");

	private final TenantDirectory tenants;

	public CognitoAccessTokens(TenantDirectory tenants) {
		this.tenants = tenants;
	}

	/**
	 * Checks, beyond the signature: expiry, the user pool (issuer), that it is an access token
	 * rather than an ID token, and that it was issued to the platform's app client.
	 */
	public static OAuth2TokenValidator<Jwt> validator(AuthProperties.Cognito cognito) {
		return new DelegatingOAuth2TokenValidator<>(
				JwtValidators.createDefaultWithIssuer(cognito.issuer()),
				new JwtClaimValidator<String>("token_use", "access"::equals),
				new JwtClaimValidator<String>("client_id", cognito.clientId()::equals));
	}

	@Override
	public AbstractAuthenticationToken convert(Jwt jwt) {
		List<String> groups = Optional.ofNullable(jwt.getClaimAsStringList(GROUPS_CLAIM)).orElse(List.of());
		Role role = groups.stream()
				.map(Role::fromGroup)
				.flatMap(Optional::stream)
				.max(Comparator.naturalOrder())
				.orElse(null);
		List<String> tenantNames = new ArrayList<>();
		for (String group : groups) {
			if (group.startsWith(TENANT_GROUP_PREFIX)) {
				String name = group.substring(TENANT_GROUP_PREFIX.length());
				if (TENANT_NAME.matcher(name).matches()) {
					tenantNames.add(name);
				}
			}
		}
		String tenantName = tenantNames.size() == 1 ? tenantNames.get(0) : null;
		UUID tenantId = tenantName == null ? null : tenants.idFor(tenantName);
		String username = Optional.ofNullable(jwt.getClaimAsString("username")).orElse(jwt.getSubject());
		return new PlatformAuthentication(
				new PlatformUser(jwt.getSubject(), username, tenantId, tenantName, role), jwt);
	}
}
