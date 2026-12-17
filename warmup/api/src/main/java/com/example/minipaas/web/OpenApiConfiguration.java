package com.example.minipaas.web;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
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
						conditions to follow progress."""));
	}
}
