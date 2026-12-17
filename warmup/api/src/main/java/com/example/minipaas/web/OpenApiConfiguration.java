package com.example.minipaas.web;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Metadata for the generated OpenAPI document ({@code /v3/api-docs}) and Swagger UI
 * ({@code /swagger-ui.html}).
 */
@Configuration(proxyBeanMethods = false)
class OpenApiConfiguration {

	@Bean
	OpenAPI controlPlaneOpenApi() {
		return new OpenAPI().info(new Info()
				.title("Mini-PaaS control plane")
				.version("v1")
				.description("""
						Every write records desired state and returns at once (202 for deploys, rollbacks and \
						deletes); the reconciler converges AWS towards it. Poll a service's status and \
						conditions to follow progress.

						Authenticate with a Cognito access token ("Authorize" button). With \
						auth.mode=dev, requests from the local machine need no token."""))
				.components(new Components().addSecuritySchemes("cognito", new SecurityScheme()
						.type(SecurityScheme.Type.HTTP)
						.scheme("bearer")
						.bearerFormat("JWT")
						.description("Cognito access token")))
				.addSecurityItem(new SecurityRequirement().addList("cognito"));
	}
}
