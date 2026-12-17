package com.example.minipaas;

import com.example.minipaas.security.AuthProperties;
import com.example.minipaas.security.CognitoAccessTokens;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/**
 * Signs tokens shaped like Cognito access tokens with a key generated for the test run. The
 * decoder below trusts that key instead of a user pool's JWKS, and applies the production
 * validators, so issuer, client, token type and expiry are checked exactly as in production.
 */
final class TestTokens {

	static final String ISSUER = "https://cognito-idp.eu-north-1.amazonaws.com/eu-north-1_TestPool";
	static final String CLIENT_ID = "test-ui-client";

	private static final KeyPair KEYS = generate();
	private static final KeyPair OTHER_KEYS = generate();

	private TestTokens() {
	}

	/** A valid access token for a user in the given Cognito groups. */
	static String accessToken(String username, String... groups) {
		return sign(KEYS, claims(username, List.of(groups)).build());
	}

	static String signedWithAnotherKey(String username, String... groups) {
		return sign(OTHER_KEYS, claims(username, List.of(groups)).build());
	}

	static String withClaim(String username, String claim, Object value, String... groups) {
		return sign(KEYS, claims(username, List.of(groups)).claim(claim, value).build());
	}

	static String expired(String username, String... groups) {
		Instant past = Instant.now().minus(Duration.ofHours(2));
		return sign(KEYS, claims(username, List.of(groups))
				.issueTime(Date.from(past))
				.expirationTime(Date.from(past.plus(Duration.ofHours(1))))
				.build());
	}

	private static JWTClaimsSet.Builder claims(String username, List<String> groups) {
		Instant now = Instant.now();
		return new JWTClaimsSet.Builder()
				.issuer(ISSUER)
				.subject(UUID.nameUUIDFromBytes(username.getBytes()).toString())
				.claim("username", username)
				.claim("client_id", CLIENT_ID)
				.claim("token_use", "access")
				.claim("scope", "openid email")
				.claim("cognito:groups", groups)
				.issueTime(Date.from(now))
				.expirationTime(Date.from(now.plus(Duration.ofHours(1))));
	}

	private static String sign(KeyPair keys, JWTClaimsSet claims) {
		try {
			SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test").build(), claims);
			jwt.sign(new RSASSASigner(keys.getPrivate()));
			return jwt.serialize();
		} catch (JOSEException exception) {
			throw new IllegalStateException(exception);
		}
	}

	private static KeyPair generate() {
		try {
			KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
			generator.initialize(2048);
			return generator.generateKeyPair();
		} catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException(exception);
		}
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class DecoderConfiguration {

		@Bean
		@Primary
		JwtDecoder testJwtDecoder() {
			NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey((RSAPublicKey) KEYS.getPublic()).build();
			decoder.setJwtValidator(CognitoAccessTokens.validator(new AuthProperties.Cognito(ISSUER, CLIENT_ID)));
			return decoder;
		}
	}
}
