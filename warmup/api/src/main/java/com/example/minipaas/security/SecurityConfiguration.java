package com.example.minipaas.security;

import com.example.minipaas.service.CurrentActor;
import com.example.minipaas.service.CurrentTenant;
import com.example.minipaas.web.ApiError;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * Authentication and authorization, in one place (spec section 12).
 *
 * <ul>
 *   <li><b>Who</b>: a Cognito access token ({@code auth.mode=cognito}), or in dev mode the local
 *       machine acting as an admin of the development tenant.</li>
 *   <li><b>What</b>: the URL rules below, by role.</li>
 *   <li><b>Which services</b>: only the user's tenant's. That is enforced where services are
 *       loaded, by {@code ServiceLookup}, so no endpoint can forget it.</li>
 * </ul>
 *
 * <p>The API is stateless and takes bearer tokens only, no cookies, so CSRF protection is off.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AuthProperties.class)
class SecurityConfiguration {

	private static final Logger log = LoggerFactory.getLogger(SecurityConfiguration.class);

	@Bean
	SecurityFilterChain apiSecurity(HttpSecurity http, AuthProperties properties,
			ObjectProvider<JwtDecoder> jwtDecoder, TenantDirectory tenants, ObjectMapper objectMapper) throws Exception {
		AuthenticationEntryPoint unauthenticated = (request, response, exception) -> {
			response.setHeader("WWW-Authenticate", "Bearer");
			write(response, objectMapper, HttpStatus.UNAUTHORIZED, ApiError.of("UNAUTHENTICATED",
					properties.mode() == AuthProperties.Mode.DEV
							? "Authentication is off (dev mode) and only accepts requests from this machine"
							: "A valid Cognito access token is required"));
		};
		AccessDeniedHandler forbidden = (request, response, exception) -> write(response, objectMapper,
				HttpStatus.FORBIDDEN, ApiError.of("FORBIDDEN",
						"Your role or tenant membership does not allow this request"));

		http.csrf(AbstractHttpConfigurer::disable)
				.cors(Customizer.withDefaults())
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.httpBasic(AbstractHttpConfigurer::disable)
				.formLogin(AbstractHttpConfigurer::disable)
				.logout(AbstractHttpConfigurer::disable)
				.requestCache(AbstractHttpConfigurer::disable)
				.exceptionHandling(exceptions -> exceptions
						.authenticationEntryPoint(unauthenticated)
						.accessDeniedHandler(forbidden))
				.authorizeHttpRequests(rules -> rules
						.requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
						// Scraped by Prometheus. On AWS it is served only on the management port, inside the VPC.
						.requestMatchers(HttpMethod.GET, "/actuator/prometheus").permitAll()
						.requestMatchers("/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**")
						.permitAll()
						.requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
						.requestMatchers(HttpMethod.GET, "/me").authenticated()
						.requestMatchers(HttpMethod.POST, "/me/dashboards-access").hasRole(Role.VIEWER.name())
						// Deleting a service tears down what it runs: admins only.
						.requestMatchers(HttpMethod.DELETE, "/services/*").hasRole(Role.ADMIN.name())
						// Applications and add-ons (ADR 0021): deleting one deletes databases.
						.requestMatchers(HttpMethod.DELETE, "/applications/*", "/addons/*").hasRole(Role.ADMIN.name())
						.requestMatchers(HttpMethod.POST, "/applications", "/applications/*/addons")
						.hasRole(Role.DEVELOPER.name())
						.requestMatchers(HttpMethod.GET, "/applications", "/applications/**", "/addons/**")
						.hasRole(Role.VIEWER.name())
						// Static sites (ADR 0024): deploying is a developer's job, deleting an admin's.
						.requestMatchers(HttpMethod.DELETE, "/sites/*").hasRole(Role.ADMIN.name())
						.requestMatchers(HttpMethod.POST, "/applications/*/sites", "/sites/*/revisions", "/sites/*/rollback")
						.hasRole(Role.DEVELOPER.name())
						.requestMatchers(HttpMethod.GET, "/sites/**").hasRole(Role.VIEWER.name())
						.requestMatchers(HttpMethod.POST, "/services", "/services/*/deploy", "/services/*/rollback")
						.hasRole(Role.DEVELOPER.name())
						.requestMatchers(HttpMethod.PUT, "/services/*/env", "/services/*/secrets/*")
						.hasRole(Role.DEVELOPER.name())
						.requestMatchers(HttpMethod.DELETE, "/services/*/secrets/*").hasRole(Role.DEVELOPER.name())
						.requestMatchers(HttpMethod.GET, "/services", "/services/**", "/audit").hasRole(Role.VIEWER.name())
						// Anything not listed above is refused, so a new endpoint is closed until given a rule.
						.anyRequest().denyAll());

		if (properties.mode() == AuthProperties.Mode.COGNITO) {
			http.oauth2ResourceServer(resourceServer -> resourceServer
					.authenticationEntryPoint(unauthenticated)
					.accessDeniedHandler(forbidden)
					.jwt(jwt -> jwt
							.decoder(jwtDecoder.getObject())
							.jwtAuthenticationConverter(new CognitoAccessTokens(tenants))));
		} else {
			log.warn("Authentication is OFF (auth.mode=dev): requests from this machine act as an admin of the "
					+ "development tenant. Set AUTH_MODE=cognito anywhere else.");
			http.addFilterBefore(new DevAuthenticationFilter(), AnonymousAuthenticationFilter.class);
		}
		return http.build();
	}

	/**
	 * Validates Cognito access tokens. Signing keys are fetched from the user pool's JWKS endpoint
	 * on first use and cached, so startup does not need AWS.
	 */
	@Bean
	@ConditionalOnProperty(name = "auth.mode", havingValue = "cognito")
	JwtDecoder cognitoJwtDecoder(AuthProperties properties) {
		AuthProperties.Cognito cognito = properties.cognito();
		if (isBlank(cognito.issuer()) || isBlank(cognito.clientId())) {
			throw new IllegalStateException(
					"auth.mode=cognito needs auth.cognito.issuer and auth.cognito.client-id");
		}
		NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(cognito.jwkSetUri()).build();
		decoder.setJwtValidator(CognitoAccessTokens.validator(cognito));
		return decoder;
	}

	@Bean
	CurrentTenant currentTenant() {
		return new SecurityCurrentTenant();
	}

	@Bean
	CurrentActor currentActor() {
		return new SecurityCurrentActor();
	}

	/**
	 * Lets the UI, served from another origin, call the API with a bearer token.
	 */
	@Bean
	CorsConfigurationSource corsConfigurationSource(AuthProperties properties) {
		CorsConfiguration cors = new CorsConfiguration();
		cors.setAllowedOrigins(properties.allowedOrigins());
		cors.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
		cors.setAllowedHeaders(List.of("Authorization", "Content-Type"));
		cors.setMaxAge(3600L);
		UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
		source.registerCorsConfiguration("/**", cors);
		return source;
	}

	private static void write(HttpServletResponse response, ObjectMapper objectMapper, HttpStatus status,
			ApiError error) throws IOException {
		response.setStatus(status.value());
		response.setContentType(MediaType.APPLICATION_JSON_VALUE);
		objectMapper.writeValue(response.getOutputStream(), error);
	}

	private static boolean isBlank(String value) {
		return value == null || value.isBlank();
	}
}
