package com.example.minipaas;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "reconciler.scheduling.enabled=false")
@Import(TestcontainersConfiguration.class)
class ControlPlaneApplicationTests {

	@LocalServerPort
	private int port;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private ObjectMapper objectMapper;

	private final TestRestTemplate restTemplate = new TestRestTemplate();

	@Test
	void healthEndpointIsAvailable() {
		var response = restTemplate.getForEntity("http://localhost:" + port + "/actuator/health", String.class);
		assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
		assertThat(response.getBody()).contains("\"status\":\"UP\"");
	}

	@Test
	void openApiDocumentDescribesTheServiceApi() throws Exception {
		var response = restTemplate.getForEntity("http://localhost:" + port + "/v3/api-docs", String.class);

		assertThat(response.getStatusCode().value()).isEqualTo(200);
		JsonNode paths = objectMapper.readTree(response.getBody()).get("paths");
		assertThat(paths.has("/services/{id}/rollback")).isTrue();
		assertThat(paths.has("/services/{id}/revisions")).isTrue();
		assertThat(paths.get("/services/{id}/deploy").get("post").get("summary").asText()).startsWith("Deploy");
		assertThat(restTemplate.getForEntity("http://localhost:" + port + "/swagger-ui/index.html", String.class)
				.getStatusCode().value()).isEqualTo(200);
	}

	@Test
	void devModeActsAsTheDevelopmentTenantAdminForLocalRequestsOnly() throws Exception {
		JsonNode me = objectMapper.readTree(
				restTemplate.getForObject("http://localhost:" + port + "/me", String.class));
		assertThat(me.get("tenantName").asText()).isEqualTo("dev");
		assertThat(me.get("role").asText()).isEqualTo("ADMIN");
		assertThat(me.get("authMode").asText()).isEqualTo("dev");

		HttpHeaders proxied = new HttpHeaders();
		proxied.set("X-Forwarded-For", "203.0.113.7");
		ResponseEntity<String> response = restTemplate.exchange("http://localhost:" + port + "/services",
				HttpMethod.GET, new HttpEntity<>(proxied), String.class);
		assertThat(response.getStatusCode().value()).isEqualTo(401);
		assertThat(response.getBody()).contains("dev mode");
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
		// The service's first deployment, from its creation, is superseded by this one.
		assertThat(jdbcTemplate.queryForList(
				"select status from deployments where service_id = ? order by created_at", String.class, serviceId))
				.containsExactly("FAILED", "PENDING");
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
		assertThat(response.getBody()).contains("\"totalElements\":2");
		assertThat(response.getBody()).as("newest first")
				.containsSubsequence("\"status\":\"PENDING\"", "\"status\":\"FAILED\"");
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
	void deployToDeletingServiceReturnsConflict() throws Exception {
		UUID serviceId = serviceId(createService("deploy-deleting-" + System.currentTimeMillis()));
		restTemplate.exchange(
				"http://localhost:" + port + "/services/" + serviceId, HttpMethod.DELETE, null, String.class);

		ResponseEntity<String> response = restTemplate.postForEntity(
				"http://localhost:" + port + "/services/" + serviceId + "/deploy",
				json("""
						{"image":"nginx:1.28","cpu":256,"memory":512,"port":8080,
						"healthCheckPath":"/","replicas":1}
						"""),
				String.class);

		assertThat(response.getStatusCode().value()).isEqualTo(409);
		assertThat(response.getBody()).contains("\"code\":\"SERVICE_DELETING\"");
		assertThat(jdbcTemplate.queryForObject(
				"select generation from services where id = ?", Long.class, serviceId)).isEqualTo(2L);
	}

	@Test
	void serviceOfAnotherTenantIsNotVisible() {
		UUID otherTenantServiceId = UUID.randomUUID();
		UUID otherTenantId = UUID.randomUUID();
		jdbcTemplate.update("insert into tenants (id, name, created_at) values (?, ?, now())",
				otherTenantId, "other-" + System.nanoTime());
		jdbcTemplate.update("""
				insert into services (id, tenant_id, name, status, created_at, updated_at)
				values (?, ?, ?, 'DELETED', now(), now())
				""", otherTenantServiceId, otherTenantId, "other-tenant-" + System.currentTimeMillis());

		ResponseEntity<String> response = restTemplate.getForEntity(
				"http://localhost:" + port + "/services/" + otherTenantServiceId, String.class);

		assertThat(response.getStatusCode().value()).isEqualTo(404);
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
	void unsupportedFargateSizeIsRejected() {
		ResponseEntity<String> response = restTemplate.postForEntity(
				"http://localhost:" + port + "/services",
				json("""
						{"name":"fargate-size-%d","image":"nginx:1.27","cpu":256,"memory":4096,
						"port":8080,"healthCheckPath":"/","replicas":1}
						""".formatted(System.currentTimeMillis())),
				String.class);

		assertThat(response.getStatusCode().value()).isEqualTo(400);
		assertThat(response.getBody()).contains("\"code\":\"INVALID_REQUEST\"").contains("Fargate does not support");
	}

	@Test
	void serviceNamesMustBeUsableAsHostNameLabels() {
		for (String name : new String[] {"1starts-with-digit", "ends-with-hyphen-", "a".repeat(55)}) {
			ResponseEntity<String> response = restTemplate.postForEntity(
					"http://localhost:" + port + "/services",
					json("""
							{"name":"%s","image":"nginx:1.27","cpu":256,"memory":512,
							"port":8080,"healthCheckPath":"/","replicas":1}
							""".formatted(name)),
					String.class);

			assertThat(response.getStatusCode().value()).as(name).isEqualTo(400);
		}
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
