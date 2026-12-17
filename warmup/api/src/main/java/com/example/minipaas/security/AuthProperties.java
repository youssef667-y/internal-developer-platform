package com.example.minipaas.security;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code auth.*}: how requests are authenticated.
 *
 * @param mode           {@code dev}: no tokens; requests from this machine act as an admin of the
 *                       development tenant, all others are refused. {@code cognito}: every request
 *                       needs a Cognito access token.
 * @param cognito        the user pool and app client whose access tokens are accepted
 * @param allowedOrigins browser origins allowed to call the API (the UI)
 */
@ConfigurationProperties("auth")
public record AuthProperties(
		@DefaultValue("dev") Mode mode,
		@DefaultValue Cognito cognito,
		@DefaultValue("http://localhost:5173") List<String> allowedOrigins) {

	public enum Mode {
		DEV,
		COGNITO
	}

	/**
	 * @param issuer   {@code https://cognito-idp.<region>.amazonaws.com/<user pool id>}
	 * @param clientId the app client the UI signs in with; tokens of other clients are refused
	 */
	public record Cognito(String issuer, String clientId) {

		public String jwkSetUri() {
			return issuer + "/.well-known/jwks.json";
		}
	}
}
