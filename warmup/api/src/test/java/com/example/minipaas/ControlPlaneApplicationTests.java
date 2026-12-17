package com.example.minipaas;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.FakeComputeProvider;
import com.example.minipaas.provider.ProviderOperation;
import com.example.minipaas.reconciler.ReconcilerEngine;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ControlPlaneApplicationTests {

	@LocalServerPort
	private int port;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ReconcilerEngine reconcilerEngine;

	@Autowired
	private ComputeProvider computeProvider;

	private final TestRestTemplate restTemplate = new TestRestTemplate();

	@Test
	void healthEndpointIsAvailable() {
		var response = restTemplate.getForEntity("http://localhost:" + port + "/actuator/health", String.class);
		assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
		assertThat(response.getBody()).contains("\"status\":\"UP\"");
	}

	@Test
	void flywayCreatesControlPlaneTables() {
		Integer services = jdbcTemplate.queryForObject(
				"select count(*) from information_schema.tables where table_schema = 'public' and table_name = 'services'",
				Integer.class);
		Integer revisions = jdbcTemplate.queryForObject(
				"select count(*) from information_schema.tables where table_schema = 'public' and table_name = 'revisions'",
				Integer.class);
		Integer deployments = jdbcTemplate.queryForObject(
				"select count(*) from information_schema.tables where table_schema = 'public' and table_name = 'deployments'",
				Integer.class);

		assertThat(services).isEqualTo(1);
		assertThat(revisions).isEqualTo(1);
		assertThat(deployments).isEqualTo(1);
	}

	@Test
	void createsServiceAndInitialRevision() {
		String name = "api-" + System.currentTimeMillis();
		ResponseEntity<String> response = createService(name);

		assertThat(response.getStatusCode().value()).isEqualTo(201);
		assertThat(response.getBody()).contains("\"name\":\"" + name + "\"");
		assertThat(response.getBody()).contains("\"generation\":1");
		assertThat(jdbcTemplate.queryForObject(
				"select count(*) from revisions r join services s on s.id = r.service_id where s.name = ?",
				Integer.class,
				name)).isEqualTo(1);
	}

	@Test
	void deployCreatesPendingDeploymentAndAdvancesGeneration() throws Exception {
		UUID serviceId = serviceId(createService("deploy-" + System.currentTimeMillis()));

		ResponseEntity<String> response = restTemplate.postForEntity(
				"http://localhost:" + port + "/services/" + serviceId + "/deploy",
				json("""
						{
						  "image": "nginx:1.28",
						  "cpu": 256,
						  "memory": 512,
						  "port": 8080,
						  "healthCheckPath": "/health",
						  "replicas": 2,
						  "env": {"MODE": "updated"}
						}
						"""),
				String.class);

		assertThat(response.getStatusCode().value()).isEqualTo(202);
		assertThat(response.getBody()).contains("\"status\":\"PENDING\"");
		assertThat(jdbcTemplate.queryForObject(
				"select generation from services where id = ?", Long.class, serviceId)).isEqualTo(2);
		assertThat(jdbcTemplate.queryForObject(
				"select count(*) from deployments where service_id = ?", Integer.class, serviceId)).isEqualTo(1);
	}

	@Test
	void deploymentHistoryIsScopedToService() throws Exception {
		UUID serviceId = serviceId(createService("history-" + System.currentTimeMillis()));
		restTemplate.postForEntity(
				"http://localhost:" + port + "/services/" + serviceId + "/deploy",
				json("""
						{"image":"nginx:1.28","cpu":256,"memory":512,"port":8080,
						"healthCheckPath":"/","replicas":1}
						"""),
				String.class);

		ResponseEntity<String> response = restTemplate.getForEntity(
				"http://localhost:" + port + "/services/" + serviceId + "/deployments",
				String.class);

		assertThat(response.getStatusCode().value()).isEqualTo(200);
		assertThat(response.getBody()).contains("\"totalElements\":1");
	}

	@Test
	void deleteMarksServiceForDeletion() throws Exception {
		UUID serviceId = serviceId(createService("delete-" + System.currentTimeMillis()));

		ResponseEntity<String> response = restTemplate.exchange(
				"http://localhost:" + port + "/services/" + serviceId,
				HttpMethod.DELETE,
				null,
				String.class);

		assertThat(response.getStatusCode().value()).isEqualTo(202);
		assertThat(response.getBody()).contains("\"status\":\"DELETING\"");
		assertThat(jdbcTemplate.queryForObject(
				"select count(*) from services where id = ?", Integer.class, serviceId)).isEqualTo(1);
	}

	@Test
	void reconcilerConvergesDeploymentAndMarksItSuccessful() throws Exception {
		reconcilerEngine.reconcileAll();
		UUID serviceId = serviceId(createService("reconcile-" + System.currentTimeMillis()));

		assertThat(reconcilerEngine.reconcileOnce()).isTrue();

		assertThat(jdbcTemplate.queryForObject(
				"select status from services where id = ?", String.class, serviceId)).isEqualTo("RUNNING");
		assertThat(jdbcTemplate.queryForObject(
				"select observed_generation from services where id = ?", Long.class, serviceId)).isEqualTo(1L);
	}

	@Test
	void reconcilerRecordsProviderFailureAndRetriesIt() throws Exception {
		reconcilerEngine.reconcileAll();
		UUID serviceId = serviceId(createService("retry-" + System.currentTimeMillis()));
		ResponseEntity<String> deployResponse = restTemplate.postForEntity(
				"http://localhost:" + port + "/services/" + serviceId + "/deploy",
				json("""
						{"image":"nginx:1.28","cpu":256,"memory":512,"port":8080,
						"healthCheckPath":"/","replicas":1}
						"""),
				String.class);
		assertThat(deployResponse.getStatusCode().value()).isEqualTo(202);

		((FakeComputeProvider) computeProvider).failNext(ProviderOperation.ENSURE_SERVICE);
		assertThat(reconcilerEngine.reconcileOnce()).isTrue();
		assertThat(jdbcTemplate.queryForObject(
				"select status from services where id = ?", String.class, serviceId)).isEqualTo("DEGRADED");
		assertThat(jdbcTemplate.queryForObject(
				"select status from deployments where service_id = ?", String.class, serviceId)).isEqualTo("FAILED");

		assertThat(reconcilerEngine.reconcileOnce()).isTrue();
		assertThat(jdbcTemplate.queryForObject(
				"select status from services where id = ?", String.class, serviceId)).isEqualTo("RUNNING");
		assertThat(jdbcTemplate.queryForObject(
				"select status from deployments where service_id = ?", String.class, serviceId)).isEqualTo("SUCCEEDED");
	}

	@Test
	void reconcilerDeletesProviderServiceAndMarksServiceDeleted() throws Exception {
		reconcilerEngine.reconcileAll();
		UUID serviceId = serviceId(createService("reconcile-delete-" + System.currentTimeMillis()));
		reconcilerEngine.reconcileOnce();

		restTemplate.exchange(
				"http://localhost:" + port + "/services/" + serviceId,
				HttpMethod.DELETE,
				null,
				String.class);

		assertThat(reconcilerEngine.reconcileOnce()).isTrue();
		assertThat(jdbcTemplate.queryForObject(
				"select status from services where id = ?", String.class, serviceId)).isEqualTo("DELETED");
	}

	@Test
	void invalidServiceRequestReturnsBadRequest() {
		ResponseEntity<String> response = restTemplate.postForEntity(
				"http://localhost:" + port + "/services",
				json("""
						{"name":"Invalid_Name","image":"nginx","cpu":0,"memory":512,
						"port":70000,"healthCheckPath":"/","replicas":0}
						"""),
				String.class);

		assertThat(response.getStatusCode().value()).isEqualTo(400);
		assertThat(response.getBody()).contains("\"code\":\"VALIDATION_FAILED\"");
	}

	@Test
	void revisionUpdatesAreRejectedByDatabase() throws Exception {
		UUID serviceId = serviceId(createService("immutable-" + System.currentTimeMillis()));
		UUID revisionId = jdbcTemplate.queryForObject(
				"select desired_revision_id from services where id = ?", UUID.class, serviceId);

		org.assertj.core.api.Assertions.assertThatThrownBy(() ->
				jdbcTemplate.update("update revisions set image = 'changed' where id = ?", revisionId))
				.hasMessageContaining("revisions are immutable");
	}

	private ResponseEntity<String> createService(String name) {
		return restTemplate.postForEntity(
				"http://localhost:" + port + "/services",
				json("""
						{"name":"%s","image":"nginx:1.27","cpu":256,"memory":512,
						"port":8080,"healthCheckPath":"/health","replicas":1,
						"env":{"MODE":"test"}}
						""".formatted(name)),
				String.class);
	}

	private UUID serviceId(ResponseEntity<String> response) throws Exception {
		JsonNode body = objectMapper.readTree(response.getBody());
		return UUID.fromString(body.get("id").asText());
	}

	private HttpEntity<String> json(String body) {
		HttpHeaders headers = new HttpHeaders();
		headers.set("Content-Type", "application/json");
		return new HttpEntity<>(body, headers);
	}
}
