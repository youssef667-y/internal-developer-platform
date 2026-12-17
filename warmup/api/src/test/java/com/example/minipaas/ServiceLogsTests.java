package com.example.minipaas;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.minipaas.provider.logs.FakeLogSource;
import com.example.minipaas.provider.logs.LogSource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;

/**
 * Phase 2, item 7: the logs endpoint, against the in-memory log source.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "reconciler.scheduling.enabled=false")
@Import(TestcontainersConfiguration.class)
class ServiceLogsTests {

	@LocalServerPort
	private int port;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private LogSource logSource;

	private final TestRestTemplate restTemplate = new TestRestTemplate();

	@Test
	void readsTheLastFifteenMinutesByDefault() throws Exception {
		UUID serviceId = createService("logs-default");

		JsonNode logs = getJson("/services/" + serviceId + "/logs");

		Instant start = Instant.parse(logs.get("start").asText());
		Instant end = Instant.parse(logs.get("end").asText());
		assertThat(ChronoUnit.MINUTES.between(start, end)).isEqualTo(15);
		assertThat(logs.get("lines").get(0).get("message").asText()).contains("fake provider");
	}

	@Test
	void filtersByTimeAndPatternAndPagesThroughResults() throws Exception {
		UUID serviceId = createService("logs-paging");
		FakeLogSource fake = (FakeLogSource) logSource;
		Instant base = Instant.parse("2026-12-17T10:00:00Z");
		for (int i = 0; i < 5; i++) {
			fake.append(serviceId, base.plusSeconds(i), "GET /health 200 #" + i, "task-a");
		}
		fake.append(serviceId, base.plusSeconds(10), "ERROR database unreachable", "task-b");
		fake.append(serviceId, base.minusSeconds(60), "before the window", "task-a");
		String window = "start=2026-12-17T10:00:00Z&end=2026-12-17T10:01:00Z";

		List<String> messages = new ArrayList<>();
		JsonNode page = getJson("/services/" + serviceId + "/logs?" + window + "&limit=4");
		page.get("lines").forEach(line -> messages.add(line.get("message").asText()));
		assertThat(page.get("nextToken").isNull()).isFalse();
		JsonNode next = getJson("/services/" + serviceId + "/logs?" + window + "&limit=4&nextToken="
				+ page.get("nextToken").asText());
		next.get("lines").forEach(line -> messages.add(line.get("message").asText()));
		assertThat(next.get("nextToken").isNull()).isTrue();
		assertThat(messages).hasSize(6).doesNotContain("before the window");
		assertThat(messages.get(0)).isEqualTo("GET /health 200 #0");

		JsonNode errors = getJson("/services/" + serviceId + "/logs?" + window + "&filter=ERROR");
		assertThat(errors.get("lines")).hasSize(1);
		assertThat(errors.get("lines").get(0).get("taskId").asText()).isEqualTo("task-b");
	}

	@Test
	void invalidQueriesAreRejected() throws Exception {
		UUID serviceId = createService("logs-invalid");
		for (String query : List.of(
				"limit=0",
				"limit=1001",
				"start=2026-12-17T10:00:00Z&end=2026-12-17T09:00:00Z",
				"start=2026-12-01T00:00:00Z&end=2026-12-17T00:00:00Z",
				"start=yesterday",
				"filter=" + "x".repeat(201))) {
			ResponseEntity<String> response = restTemplate.getForEntity(
					url("/services/" + serviceId + "/logs?" + query), String.class);
			assertThat(response.getStatusCode().value()).as(query).isEqualTo(400);
			assertThat(response.getBody()).contains("INVALID_REQUEST");
		}
	}

	@Test
	void unknownServiceAndProviderFailureAreReported() throws Exception {
		assertThat(restTemplate.getForEntity(url("/services/" + UUID.randomUUID() + "/logs"), String.class)
				.getStatusCode().value()).isEqualTo(404);

		UUID serviceId = createService("logs-down");
		((FakeLogSource) logSource).failNext();
		ResponseEntity<String> response = restTemplate.getForEntity(url("/services/" + serviceId + "/logs"),
				String.class);
		assertThat(response.getStatusCode().value()).isEqualTo(502);
		assertThat(response.getBody()).contains("PROVIDER_UNAVAILABLE");
	}

	private UUID createService(String prefix) throws Exception {
		HttpHeaders headers = new HttpHeaders();
		headers.set("Content-Type", "application/json");
		ResponseEntity<String> response = restTemplate.postForEntity(url("/services"), new HttpEntity<>("""
				{"name":"%s-%d","image":"nginx:1.27","cpu":256,"memory":512,
				"port":8080,"healthCheckPath":"/health","replicas":1}
				""".formatted(prefix, System.nanoTime()), headers), String.class);
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
		return UUID.fromString(objectMapper.readTree(response.getBody()).get("id").asText());
	}

	private JsonNode getJson(String path) throws Exception {
		ResponseEntity<String> response = restTemplate.getForEntity(url(path), String.class);
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
		return objectMapper.readTree(response.getBody());
	}

	private String url(String path) {
		return "http://localhost:" + port + path;
	}
}
