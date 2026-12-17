package com.example.minipaas;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.FakeComputeProvider;
import com.example.minipaas.reconciler.ReconcilerEngine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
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
 * Phase 2, item 1: revisions and rollback. A rollback is an ordinary deployment of an earlier,
 * immutable revision, so these tests drive it through the API and the reconciler against the fake
 * provider.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "reconciler.scheduling.enabled=false")
@Import(TestcontainersConfiguration.class)
class RevisionsAndRollbackTests {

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

	private final TestRestTemplate restTemplate = new TestRestTemplate();
	private FakeComputeProvider provider;

	@BeforeEach
	void resetProvider() {
		provider = (FakeComputeProvider) computeProvider;
		provider.clearFailures();
	}

	@AfterEach
	void clearInjectedFailures() {
		provider.clearFailures();
	}

	@Test
	void revisionsAreListedNewestFirstWithDesiredAndLiveFlags() throws Exception {
		UUID serviceId = createService("revisions");
		reconciler.reconcile(serviceId);
		deploy(serviceId, "nginx:1.28");

		JsonNode page = getJson("/services/" + serviceId + "/revisions");

		JsonNode revisions = page.get("content");
		assertThat(revisions).hasSize(2);
		assertThat(revisions.get(0).get("number").asInt()).isEqualTo(2);
		assertThat(revisions.get(0).get("image").asText()).isEqualTo("nginx:1.28");
		assertThat(revisions.get(0).get("desired").asBoolean()).isTrue();
		assertThat(revisions.get(0).get("live").asBoolean()).as("not rolled out yet").isFalse();
		assertThat(revisions.get(1).get("number").asInt()).isEqualTo(1);
		assertThat(revisions.get(1).get("desired").asBoolean()).isFalse();
		assertThat(revisions.get(1).get("live").asBoolean()).isTrue();
		assertThat(revisions.get(1).get("env").get("MODE").asText()).isEqualTo("test");
		assertThat(page.get("page").get("totalElements").asInt()).isEqualTo(2);

		JsonNode service = getJson("/services/" + serviceId);
		assertThat(service.get("desiredRevisionNumber").asInt()).isEqualTo(2);
		assertThat(service.get("liveRevisionNumber").asInt()).isEqualTo(1);
	}

	@Test
	void singleRevisionIsReadable() throws Exception {
		UUID serviceId = createService("one-revision");
		UUID revisionId = desiredRevisionId(serviceId);

		JsonNode revision = getJson("/services/" + serviceId + "/revisions/" + revisionId);

		assertThat(revision.get("id").asText()).isEqualTo(revisionId.toString());
		assertThat(revision.get("number").asInt()).isEqualTo(1);
		assertThat(revision.get("healthCheckPath").asText()).isEqualTo("/health");
	}

	@Test
	void rollbackAfterAFailedDeployRestoresTheRevisionStillServing() throws Exception {
		UUID serviceId = createService("rollback-failed");
		reconciler.reconcile(serviceId);
		UUID goodRevision = desiredRevisionId(serviceId);
		deploy(serviceId, "nginx:does-not-exist");
		provider.failNextRollout("ECS deployment circuit breaker: tasks failed to start.");
		reconciler.reconcile(serviceId);
		assertThat(status(serviceId)).isEqualTo("DEGRADED");

		ResponseEntity<String> response = rollback(serviceId, null);

		assertThat(response.getStatusCode().value()).isEqualTo(202);
		JsonNode deployment = objectMapper.readTree(response.getBody());
		assertThat(deployment.get("kind").asText()).isEqualTo("ROLLBACK");
		assertThat(deployment.get("status").asText()).isEqualTo("PENDING");
		assertThat(deployment.get("revisionNumber").asInt()).isEqualTo(1);
		assertThat(desiredRevisionId(serviceId)).isEqualTo(goodRevision);
		assertThat(generation(serviceId)).isEqualTo(3L);

		reconciler.reconcile(serviceId);

		assertThat(latestDeployment(serviceId, "status")).isEqualTo("SUCCEEDED");
		assertThat(status(serviceId)).isEqualTo("RUNNING");
		assertThat(lastError(serviceId)).isNull();
		assertThat(provider.runningRevision(serviceId)).isEqualTo(goodRevision.toString());
		assertThat(revisionCount(serviceId)).as("a rollback creates no revision").isEqualTo(2);
		JsonNode service = getJson("/services/" + serviceId);
		assertThat(condition(service.get("conditions"), "Degraded")).isEqualTo("False/AsExpected");
		assertThat(condition(service.get("conditions"), "Progressing"))
				.isEqualTo("False/DeploymentSucceeded");
	}

	@Test
	void rollbackToAnExplicitRevisionAndRollingBackAgainUndoesIt() throws Exception {
		UUID serviceId = createService("rollback-explicit");
		reconciler.reconcile(serviceId);
		UUID first = desiredRevisionId(serviceId);
		deploy(serviceId, "nginx:1.28");
		reconciler.reconcile(serviceId);
		deploy(serviceId, "nginx:1.29");
		reconciler.reconcile(serviceId);
		UUID third = desiredRevisionId(serviceId);

		assertThat(rollback(serviceId, first).getStatusCode().value()).isEqualTo(202);
		reconciler.reconcile(serviceId);
		assertThat(provider.runningRevision(serviceId)).isEqualTo(first.toString());
		assertThat(status(serviceId)).isEqualTo("RUNNING");

		// Without a revision, the target is the last other revision that worked: the one rolled back from.
		ResponseEntity<String> again = rollback(serviceId, null);
		assertThat(objectMapper.readTree(again.getBody()).get("revisionNumber").asInt()).isEqualTo(3);
		reconciler.reconcile(serviceId);
		assertThat(provider.runningRevision(serviceId)).isEqualTo(third.toString());

		List<String> history = new ArrayList<>();
		for (JsonNode deployment : getJson("/services/" + serviceId + "/deployments").get("content")) {
			history.add(deployment.get("kind").asText() + ":" + deployment.get("revisionNumber").asInt()
					+ ":" + deployment.get("status").asText());
		}
		assertThat(history).as("newest first").containsExactly(
				"ROLLBACK:3:SUCCEEDED",
				"ROLLBACK:1:SUCCEEDED",
				"DEPLOY:3:SUCCEEDED",
				"DEPLOY:2:SUCCEEDED",
				"CREATE:1:SUCCEEDED");
	}

	@Test
	void rollbackDuringARolloutSupersedesIt() throws Exception {
		UUID serviceId = createService("rollback-mid-rollout");
		reconciler.reconcile(serviceId);
		UUID first = desiredRevisionId(serviceId);
		provider.setRolloutObserves(5);
		deploy(serviceId, "nginx:1.28");
		reconciler.reconcile(serviceId);
		assertThat(latestDeployment(serviceId, "status")).isEqualTo("IN_PROGRESS");
		provider.setRolloutObserves(0);

		assertThat(rollback(serviceId, null).getStatusCode().value()).isEqualTo(202);

		assertThat(jdbcTemplate.queryForList(
				"select kind || ':' || status from deployments where service_id = ? order by created_at",
				String.class, serviceId))
				.containsExactly("CREATE:SUCCEEDED", "DEPLOY:FAILED", "ROLLBACK:PENDING");
		assertThat(latestDeployment(serviceId, "error")).isNull();
		expireLease(serviceId);
		reconciler.reconcile(serviceId);
		assertThat(latestDeployment(serviceId, "status")).isEqualTo("SUCCEEDED");
		assertThat(provider.runningRevision(serviceId)).isEqualTo(first.toString());
	}

	@Test
	void rollbackWithoutAnEarlierSuccessfulRevisionIsRefused() throws Exception {
		UUID serviceId = createService("rollback-nothing");
		reconciler.reconcile(serviceId);

		ResponseEntity<String> response = rollback(serviceId, null);

		assertThat(response.getStatusCode().value()).isEqualTo(409);
		assertThat(response.getBody()).contains("\"code\":\"ROLLBACK_NOT_POSSIBLE\"");
		assertThat(generation(serviceId)).isEqualTo(1L);
	}

	@Test
	void rollbackToTheDesiredRevisionIsRefusedUnlessItFailed() throws Exception {
		UUID serviceId = createService("rollback-same");
		reconciler.reconcile(serviceId);
		UUID first = desiredRevisionId(serviceId);

		ResponseEntity<String> response = rollback(serviceId, first);
		assertThat(response.getStatusCode().value()).isEqualTo(409);
		assertThat(response.getBody()).contains("already the service's desired revision");

		// A failed revision may be deployed again, for example after its image was fixed in place.
		deploy(serviceId, "nginx:flaky");
		UUID flaky = desiredRevisionId(serviceId);
		provider.failNextRollout("tasks failed to start");
		reconciler.reconcile(serviceId);
		assertThat(rollback(serviceId, flaky).getStatusCode().value()).isEqualTo(202);
	}

	@Test
	void revisionOfAnotherServiceIsNotFound() throws Exception {
		UUID serviceId = createService("rollback-own");
		UUID otherServiceId = createService("rollback-other");
		UUID otherRevision = desiredRevisionId(otherServiceId);

		ResponseEntity<String> rollback = rollback(serviceId, otherRevision);
		ResponseEntity<String> deploy = restTemplate.postForEntity(
				url("/services/" + serviceId + "/deploy"),
				json("{\"revisionId\":\"" + otherRevision + "\"}"),
				String.class);
		ResponseEntity<String> read = restTemplate.getForEntity(
				url("/services/" + serviceId + "/revisions/" + otherRevision), String.class);

		for (ResponseEntity<String> response : List.of(rollback, deploy, read)) {
			assertThat(response.getStatusCode().value()).isEqualTo(404);
			assertThat(response.getBody()).contains("\"code\":\"REVISION_NOT_FOUND\"");
		}
	}

	@Test
	void deployingAnExistingRevisionByIdWorks() throws Exception {
		UUID serviceId = createService("redeploy-by-id");
		reconciler.reconcile(serviceId);
		UUID first = desiredRevisionId(serviceId);
		deploy(serviceId, "nginx:1.28");
		reconciler.reconcile(serviceId);

		ResponseEntity<String> response = restTemplate.postForEntity(
				url("/services/" + serviceId + "/deploy"),
				json("{\"revisionId\":\"" + first + "\"}"),
				String.class);

		assertThat(response.getStatusCode().value()).isEqualTo(202);
		assertThat(objectMapper.readTree(response.getBody()).get("kind").asText()).isEqualTo("DEPLOY");
		reconciler.reconcile(serviceId);
		assertThat(provider.runningRevision(serviceId)).isEqualTo(first.toString());
	}

	@Test
	void rollbackOfADeletingServiceIsRefused() throws Exception {
		UUID serviceId = createService("rollback-deleting");
		reconciler.reconcile(serviceId);
		deploy(serviceId, "nginx:1.28");
		reconciler.reconcile(serviceId);
		restTemplate.exchange(url("/services/" + serviceId), HttpMethod.DELETE, null, String.class);

		ResponseEntity<String> response = rollback(serviceId, null);

		assertThat(response.getStatusCode().value()).isEqualTo(409);
		assertThat(response.getBody()).contains("\"code\":\"SERVICE_DELETING\"");
	}

	@Test
	void badRequestsGetAConsistentError() throws Exception {
		UUID serviceId = createService("bad-requests");

		ResponseEntity<String> badSort = restTemplate.getForEntity(
				url("/services/" + serviceId + "/revisions?sort=nope"), String.class);
		ResponseEntity<String> badId = restTemplate.getForEntity(url("/services/not-a-uuid"), String.class);
		ResponseEntity<String> badBody = restTemplate.postForEntity(
				url("/services/" + serviceId + "/rollback"), json("{\"revisionId\": 42"), String.class);

		for (ResponseEntity<String> response : List.of(badSort, badId, badBody)) {
			assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(400);
			assertThat(response.getBody()).contains("\"code\":\"INVALID_REQUEST\"");
		}
		assertThat(restTemplate.getForEntity(url("/services/" + UUID.randomUUID() + "/revisions"), String.class)
				.getStatusCode().value()).isEqualTo(404);
	}

	// --- Helpers ---------------------------------------------------------------------------

	private UUID createService(String prefix) throws Exception {
		String name = prefix + "-" + System.nanoTime();
		ResponseEntity<String> response = restTemplate.postForEntity(
				url("/services"),
				json("""
						{"name":"%s","image":"nginx:1.27","cpu":256,"memory":512,
						"port":8080,"healthCheckPath":"/health","replicas":1,"env":{"MODE":"test"}}
						""".formatted(name)),
				String.class);
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
		return UUID.fromString(objectMapper.readTree(response.getBody()).get("id").asText());
	}

	private void deploy(UUID serviceId, String image) {
		ResponseEntity<String> response = restTemplate.postForEntity(
				url("/services/" + serviceId + "/deploy"),
				json("""
						{"image":"%s","cpu":256,"memory":512,"port":8080,
						"healthCheckPath":"/health","replicas":1}
						""".formatted(image)),
				String.class);
		assertThat(response.getStatusCode().is2xxSuccessful()).as(response.getBody()).isTrue();
	}

	private ResponseEntity<String> rollback(UUID serviceId, UUID revisionId) {
		HttpEntity<String> body = revisionId == null
				? new HttpEntity<>(null, new HttpHeaders())
				: json("{\"revisionId\":\"" + revisionId + "\"}");
		return restTemplate.postForEntity(url("/services/" + serviceId + "/rollback"), body, String.class);
	}

	private JsonNode getJson(String path) throws Exception {
		ResponseEntity<String> response = restTemplate.getForEntity(url(path), String.class);
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
		return objectMapper.readTree(response.getBody());
	}

	private static String condition(JsonNode conditions, String type) {
		for (JsonNode condition : conditions) {
			if (type.equals(condition.get("type").asText())) {
				return condition.get("status").asText() + "/" + condition.get("reason").asText();
			}
		}
		throw new AssertionError("no condition " + type + " in " + conditions);
	}

	private void expireLease(UUID serviceId) {
		jdbcTemplate.update("update services set locked_until = now() - interval '1 second' where id = ?", serviceId);
	}

	private UUID desiredRevisionId(UUID serviceId) {
		return jdbcTemplate.queryForObject(
				"select desired_revision_id from services where id = ?", UUID.class, serviceId);
	}

	private String status(UUID serviceId) {
		return jdbcTemplate.queryForObject("select status from services where id = ?", String.class, serviceId);
	}

	private String lastError(UUID serviceId) {
		return jdbcTemplate.queryForObject("select last_error from services where id = ?", String.class, serviceId);
	}

	private Long generation(UUID serviceId) {
		return jdbcTemplate.queryForObject("select generation from services where id = ?", Long.class, serviceId);
	}

	private Integer revisionCount(UUID serviceId) {
		return jdbcTemplate.queryForObject(
				"select count(*) from revisions where service_id = ?", Integer.class, serviceId);
	}

	private String latestDeployment(UUID serviceId, String column) {
		return jdbcTemplate.queryForObject(
				"select " + column + " from deployments where service_id = ? order by created_at desc limit 1",
				String.class, serviceId);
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
