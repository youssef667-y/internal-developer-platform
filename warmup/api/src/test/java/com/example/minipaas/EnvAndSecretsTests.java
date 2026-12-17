package com.example.minipaas;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.minipaas.domain.RevisionRepository;
import com.example.minipaas.domain.SecretReference;
import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.FakeComputeProvider;
import com.example.minipaas.provider.ProviderOperation;
import com.example.minipaas.provider.secrets.FakeSecretStore;
import com.example.minipaas.provider.secrets.SecretStore;
import com.example.minipaas.reconciler.ReconcilerEngine;
import com.example.minipaas.service.DevTenant;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Phase 2, item 2: environment variables and secrets. Secret values go to the secret store (the
 * in-memory fake here) and never into Postgres.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "reconciler.scheduling.enabled=false")
@Import(TestcontainersConfiguration.class)
class EnvAndSecretsTests {

	@LocalServerPort
	private int port;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ReconcilerEngine reconciler;

	@Autowired
	private ComputeProvider computeProvider;

	@Autowired
	private SecretStore secretStore;

	@Autowired
	private RevisionRepository revisionRepository;

	private final TestRestTemplate restTemplate = new TestRestTemplate();
	private FakeComputeProvider provider;
	private FakeSecretStore secrets;

	@BeforeEach
	void resetFakes() {
		provider = (FakeComputeProvider) computeProvider;
		secrets = (FakeSecretStore) secretStore;
		provider.clearFailures();
		secrets.clearFailures();
	}

	@AfterEach
	void clearInjectedFailures() {
		provider.clearFailures();
		secrets.clearFailures();
	}

	// --- Environment variables -------------------------------------------------------------

	@Test
	void replacingTheEnvironmentDeploysANewRevisionOfTheSameImage() throws Exception {
		UUID serviceId = createService("env");
		reconciler.reconcile(serviceId);

		ResponseEntity<String> response = put("/services/" + serviceId + "/env",
				"{\"env\":{\"MODE\":\"production\",\"FEATURE_X\":\"on\"}}");

		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(202);
		JsonNode deployment = objectMapper.readTree(response.getBody());
		assertThat(deployment.get("kind").asText()).isEqualTo("CONFIG");
		assertThat(deployment.get("revisionNumber").asInt()).isEqualTo(2);

		JsonNode env = getJson("/services/" + serviceId + "/env");
		assertThat(env.get("revisionNumber").asInt()).isEqualTo(2);
		assertThat(env.get("env").get("MODE").asText()).isEqualTo("production");
		assertThat(env.get("env").get("FEATURE_X").asText()).isEqualTo("on");
		JsonNode revision = getJson("/services/" + serviceId + "/revisions").get("content").get(0);
		assertThat(revision.get("image").asText()).isEqualTo("nginx:1.27");
		assertThat(revision.get("cpu").asInt()).isEqualTo(256);

		reconciler.reconcile(serviceId);
		assertThat(provider.runningRevision(serviceId)).isEqualTo(desiredRevisionId(serviceId).toString());
		assertThat(status(serviceId)).isEqualTo("RUNNING");
	}

	@Test
	void invalidEnvironmentVariablesAreRejected() throws Exception {
		UUID serviceId = createService("env-invalid");
		String longValue = "x".repeat(4097);

		for (String body : List.of(
				"{\"env\":{\"1STARTS_WITH_DIGIT\":\"x\"}}",
				"{\"env\":{\"HAS-HYPHEN\":\"x\"}}",
				"{\"env\":{\"AWS_REGION\":\"eu-west-1\"}}",
				"{\"env\":{\"ecs_anything\":\"x\"}}",
				"{\"env\":{\"TOO_LONG\":\"" + longValue + "\"}}")) {
			ResponseEntity<String> response = put("/services/" + serviceId + "/env", body);
			assertThat(response.getStatusCode().value()).as(body).isEqualTo(400);
			assertThat(response.getBody()).contains("INVALID_REQUEST");
		}
		assertThat(put("/services/" + serviceId + "/env", "{}").getStatusCode().value())
				.as("env is required").isEqualTo(400);
		assertThat(generation(serviceId)).isEqualTo(1L);
		assertThat(revisionCount(serviceId)).isEqualTo(1);
	}

	@Test
	void creatingAServiceValidatesItsEnvironment() {
		ResponseEntity<String> response = restTemplate.postForEntity(url("/services"), json("""
				{"name":"env-create-%d","image":"nginx:1.27","cpu":256,"memory":512,
				"port":8080,"healthCheckPath":"/","replicas":1,"env":{"AWS_SECRET_ACCESS_KEY":"x"}}
				""".formatted(System.nanoTime())), String.class);

		assertThat(response.getStatusCode().value()).isEqualTo(400);
		assertThat(response.getBody()).contains("reserved by the platform");
	}

	// --- Deploying with partial changes ------------------------------------------------------

	@Test
	void deployKeepsWhatTheRequestLeavesOutIncludingSecrets() throws Exception {
		UUID serviceId = createService("deploy-patch");
		putSecret(serviceId, "API_TOKEN", "token-" + System.nanoTime());

		ResponseEntity<String> imageOnly = post("/services/" + serviceId + "/deploy", "{\"image\":\"nginx:1.29\"}");
		assertThat(imageOnly.getStatusCode().value()).as(imageOnly.getBody()).isEqualTo(202);
		JsonNode revision = getJson("/services/" + serviceId + "/revisions").get("content").get(0);
		assertThat(revision.get("number").asInt()).isEqualTo(3);
		assertThat(revision.get("image").asText()).isEqualTo("nginx:1.29");
		assertThat(revision.get("memory").asInt()).isEqualTo(512);
		assertThat(revision.get("healthCheckPath").asText()).isEqualTo("/health");
		assertThat(revision.get("env").get("MODE").asText()).isEqualTo("test");
		assertThat(revision.get("secrets").get(0).asText()).isEqualTo("API_TOKEN");

		ResponseEntity<String> scale = post("/services/" + serviceId + "/deploy", "{\"replicas\":3}");
		assertThat(scale.getStatusCode().value()).isEqualTo(202);
		assertThat(objectMapper.readTree(scale.getBody()).get("revisionNumber").asInt())
				.as("scaling makes no new revision").isEqualTo(3);
		assertThat(jdbcTemplate.queryForObject("select replicas from services where id = ?", Integer.class,
				serviceId)).isEqualTo(3);

		assertThat(post("/services/" + serviceId + "/deploy", "{}").getStatusCode().value()).isEqualTo(400);
		assertThat(post("/services/" + serviceId + "/deploy", "{\"image\":\"  \"}").getStatusCode().value())
				.isEqualTo(400);
		assertThat(post("/services/" + serviceId + "/deploy", "{\"healthCheckPath\":\"health\"}")
				.getStatusCode().value()).isEqualTo(400);
	}

	// --- Secrets -----------------------------------------------------------------------------

	@Test
	void secretValuesGoToTheSecretStoreAndNeverIntoTheDatabaseOrResponses() throws Exception {
		UUID serviceId = createService("secret");
		String value = "s3cr3t-" + System.nanoTime();

		ResponseEntity<String> response = put("/services/" + serviceId + "/secrets/DB_PASSWORD",
				"{\"value\":\"" + value + "\"}");

		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(202);
		assertThat(objectMapper.readTree(response.getBody()).get("kind").asText()).isEqualTo("CONFIG");
		assertThat(secrets.names(DevTenant.ID, serviceId)).containsExactly("DB_PASSWORD");
		SecretReference reference = desiredSecret(serviceId, "DB_PASSWORD");
		assertThat(secrets.value(reference)).isEqualTo(value);

		for (String table : List.of("services", "revisions", "deployments")) {
			assertThat(jdbcTemplate.queryForObject(
					"select count(*) from " + table + " t where t::text like ?", Integer.class, "%" + value + "%"))
					.as("secret value in table " + table).isZero();
		}
		assertThat(jdbcTemplate.queryForObject(
				"select secrets->'DB_PASSWORD'->>'versionId' from revisions where id = ?", String.class,
				desiredRevisionId(serviceId))).isEqualTo(reference.versionId());

		String listed = restTemplate.getForObject(url("/services/" + serviceId + "/secrets"), String.class);
		String revisions = restTemplate.getForObject(url("/services/" + serviceId + "/revisions"), String.class);
		String api = restTemplate.getForObject(url("/v3/api-docs"), String.class);
		assertThat(listed).contains("\"name\":\"DB_PASSWORD\"").contains("updatedAt");
		for (String body : List.of(listed, revisions, response.getBody())) {
			assertThat(body).doesNotContain(value).doesNotContain("arn:").doesNotContain("versionId");
		}
		assertThat(api).contains("/services/{id}/secrets/{name}");
	}

	@Test
	void changingASecretPinsANewVersionAndARollbackRestoresTheOldValue() throws Exception {
		UUID serviceId = createService("secret-rotate");
		putSecret(serviceId, "API_KEY", "first");
		reconciler.reconcile(serviceId);
		putSecret(serviceId, "API_KEY", "second");
		reconciler.reconcile(serviceId);
		assertThat(secrets.value(desiredSecret(serviceId, "API_KEY"))).isEqualTo("second");

		ResponseEntity<String> rollback = post("/services/" + serviceId + "/rollback", null);

		assertThat(rollback.getStatusCode().value()).as(rollback.getBody()).isEqualTo(202);
		assertThat(secrets.value(desiredSecret(serviceId, "API_KEY"))).isEqualTo("first");
		reconciler.reconcile(serviceId);
		assertThat(status(serviceId)).isEqualTo("RUNNING");
	}

	@Test
	void secretAndEnvironmentVariableNamesCannotCollide() throws Exception {
		UUID serviceId = createService("secret-collide");

		ResponseEntity<String> secretNamedLikeEnv = put("/services/" + serviceId + "/secrets/MODE", "{\"value\":\"x\"}");
		assertThat(secretNamedLikeEnv.getStatusCode().value()).isEqualTo(400);
		assertThat(secretNamedLikeEnv.getBody()).contains("plain environment variable");
		assertThat(secrets.names(DevTenant.ID, serviceId)).as("nothing written to the store").isEmpty();

		putSecret(serviceId, "TOKEN", "x");
		ResponseEntity<String> envNamedLikeSecret = put("/services/" + serviceId + "/env", "{\"env\":{\"TOKEN\":\"y\"}}");
		assertThat(envNamedLikeSecret.getStatusCode().value()).isEqualTo(400);
		assertThat(envNamedLikeSecret.getBody()).contains("already a secret");
	}

	@Test
	void invalidSecretsAreRejectedBeforeAnythingIsWritten() throws Exception {
		UUID serviceId = createService("secret-invalid");

		assertThat(put("/services/" + serviceId + "/secrets/BAD-NAME", "{\"value\":\"x\"}").getStatusCode().value())
				.isEqualTo(400);
		assertThat(put("/services/" + serviceId + "/secrets/AWS_ACCESS_KEY_ID", "{\"value\":\"x\"}")
				.getStatusCode().value()).isEqualTo(400);
		assertThat(put("/services/" + serviceId + "/secrets/EMPTY", "{\"value\":\"\"}").getStatusCode().value())
				.isEqualTo(400);
		assertThat(put("/services/" + serviceId + "/secrets/MISSING", "{}").getStatusCode().value()).isEqualTo(400);
		assertThat(secrets.names(DevTenant.ID, serviceId)).isEmpty();
		assertThat(revisionCount(serviceId)).isEqualTo(1);
	}

	@Test
	void removingASecretDeploysARevisionWithoutItButKeepsItForRollbacks() throws Exception {
		UUID serviceId = createService("secret-remove");
		putSecret(serviceId, "TOKEN", "x");

		ResponseEntity<String> removed = restTemplate.exchange(
				url("/services/" + serviceId + "/secrets/TOKEN"), HttpMethod.DELETE, null, String.class);

		assertThat(removed.getStatusCode().value()).isEqualTo(202);
		assertThat(getJson("/services/" + serviceId + "/secrets").get("secrets")).isEmpty();
		assertThat(secrets.names(DevTenant.ID, serviceId)).containsExactly("TOKEN");
		ResponseEntity<String> again = restTemplate.exchange(
				url("/services/" + serviceId + "/secrets/TOKEN"), HttpMethod.DELETE, null, String.class);
		assertThat(again.getStatusCode().value()).isEqualTo(404);
		assertThat(again.getBody()).contains("SECRET_NOT_FOUND");
	}

	@Test
	void secretStoreFailureLeavesTheServiceUnchanged() throws Exception {
		UUID serviceId = createService("secret-store-down");
		secrets.failNext(ProviderOperation.PUT_SECRET);

		ResponseEntity<String> response = put("/services/" + serviceId + "/secrets/TOKEN", "{\"value\":\"x\"}");

		assertThat(response.getStatusCode().value()).isEqualTo(502);
		assertThat(response.getBody()).contains("PROVIDER_UNAVAILABLE").doesNotContain("Injected");
		assertThat(generation(serviceId)).isEqualTo(1L);
		assertThat(revisionCount(serviceId)).isEqualTo(1);
	}

	@Test
	void secretsOfADeletingServiceCannotBeSet() throws Exception {
		UUID serviceId = createService("secret-deleting");
		restTemplate.exchange(url("/services/" + serviceId), HttpMethod.DELETE, null, String.class);

		ResponseEntity<String> response = put("/services/" + serviceId + "/secrets/TOKEN", "{\"value\":\"x\"}");

		assertThat(response.getStatusCode().value()).isEqualTo(409);
		assertThat(secrets.names(DevTenant.ID, serviceId)).isEmpty();
	}

	@Test
	void deletingTheServiceDeletesItsSecretsAndRetriesIfThatFails() throws Exception {
		UUID serviceId = createService("secret-teardown");
		putSecret(serviceId, "TOKEN", "x");
		putSecret(serviceId, "OTHER", "y");
		reconciler.reconcile(serviceId);
		restTemplate.exchange(url("/services/" + serviceId), HttpMethod.DELETE, null, String.class);
		secrets.failNext(ProviderOperation.DELETE_SECRETS);

		reconciler.reconcile(serviceId);
		assertThat(status(serviceId)).isEqualTo("DELETING");
		assertThat(jdbcTemplate.queryForObject("select last_error from services where id = ?", String.class,
				serviceId)).contains("DELETE_SECRETS");
		assertThat(secrets.names(DevTenant.ID, serviceId)).hasSize(2);

		jdbcTemplate.update("update services set locked_until = now() - interval '1 second' where id = ?", serviceId);
		reconciler.reconcile(serviceId);
		assertThat(status(serviceId)).isEqualTo("DELETED");
		assertThat(secrets.names(DevTenant.ID, serviceId)).isEmpty();
	}

	// --- Helpers -----------------------------------------------------------------------------

	private UUID createService(String prefix) throws Exception {
		ResponseEntity<String> response = restTemplate.postForEntity(url("/services"), json("""
				{"name":"%s-%d","image":"nginx:1.27","cpu":256,"memory":512,
				"port":8080,"healthCheckPath":"/health","replicas":1,"env":{"MODE":"test"}}
				""".formatted(prefix, System.nanoTime())), String.class);
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
		return UUID.fromString(objectMapper.readTree(response.getBody()).get("id").asText());
	}

	private void putSecret(UUID serviceId, String name, String value) {
		ResponseEntity<String> response = put("/services/" + serviceId + "/secrets/" + name,
				"{\"value\":\"" + value + "\"}");
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(202);
	}

	private SecretReference desiredSecret(UUID serviceId, String name) {
		Map<String, SecretReference> refs = revisionRepository.findById(desiredRevisionId(serviceId))
				.orElseThrow().getSecrets();
		return refs.get(name);
	}

	private ResponseEntity<String> put(String path, String body) {
		return restTemplate.exchange(url(path), HttpMethod.PUT, json(body), String.class);
	}

	private ResponseEntity<String> post(String path, String body) {
		HttpEntity<String> entity = body == null ? new HttpEntity<>(null, new HttpHeaders()) : json(body);
		return restTemplate.postForEntity(url(path), entity, String.class);
	}

	private JsonNode getJson(String path) throws Exception {
		ResponseEntity<String> response = restTemplate.getForEntity(url(path), String.class);
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
		return objectMapper.readTree(response.getBody());
	}

	private UUID desiredRevisionId(UUID serviceId) {
		return jdbcTemplate.queryForObject(
				"select desired_revision_id from services where id = ?", UUID.class, serviceId);
	}

	private String status(UUID serviceId) {
		return jdbcTemplate.queryForObject("select status from services where id = ?", String.class, serviceId);
	}

	private Long generation(UUID serviceId) {
		return jdbcTemplate.queryForObject("select generation from services where id = ?", Long.class, serviceId);
	}

	private Integer revisionCount(UUID serviceId) {
		return jdbcTemplate.queryForObject(
				"select count(*) from revisions where service_id = ?", Integer.class, serviceId);
	}

	private String url(String path) {
		return "http://localhost:" + port + path;
	}

	private HttpEntity<String> json(String body) {
		HttpHeaders headers = new HttpHeaders();
		headers.set("Content-Type", "application/json");
		return new HttpEntity<>(body, headers);
	}
}
