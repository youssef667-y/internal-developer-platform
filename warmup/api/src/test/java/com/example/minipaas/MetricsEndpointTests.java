package com.example.minipaas;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;

/**
 * Prometheus can scrape the platform metrics without a token, in Cognito mode too; on AWS the
 * endpoint is only served on the management port, which the load balancer never forwards to.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
		"reconciler.scheduling.enabled=false",
		"auth.mode=cognito",
		"auth.cognito.issuer=" + TestTokens.ISSUER,
		"auth.cognito.client-id=" + TestTokens.CLIENT_ID})
@AutoConfigureObservability
@Import({TestcontainersConfiguration.class, TestTokens.DecoderConfiguration.class})
class MetricsEndpointTests {

	@LocalServerPort
	private int port;

	private final TestRestTemplate restTemplate = new TestRestTemplate();

	@Test
	void prometheusScrapesPlatformMetrics() {
		restTemplate.getForEntity("http://localhost:" + port + "/actuator/health", String.class);

		ResponseEntity<String> response = restTemplate.getForEntity(
				"http://localhost:" + port + "/actuator/prometheus", String.class);

		assertThat(response.getStatusCode().value()).isEqualTo(200);
		assertThat(response.getBody())
				.contains("reconciler_queue_depth{application=\"control-plane\"}")
				.contains("reconciler_deployments_stalled")
				.contains("platform_services{application=\"control-plane\",status=\"running\"}")
				.contains("http_server_requests_seconds_bucket")
				.contains("hikaricp_connections_active")
				.contains("jvm_memory_used_bytes");
	}

	@Test
	void otherActuatorEndpointsStayClosed() {
		assertThat(restTemplate.getForEntity("http://localhost:" + port + "/actuator/env", String.class)
				.getStatusCode().value()).isIn(401, 403, 404);
	}
}
