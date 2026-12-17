package com.example.minipaas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.FakeComputeProvider;
import com.example.minipaas.provider.ProviderOperation;
import com.example.minipaas.provider.ServiceSpec;
import com.example.minipaas.reconciler.ReconcilerEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Reconciler behaviour against the fake provider and a real Postgres. The scheduled resync is
 * disabled so that each test drives the reconciler explicitly. Times written to the database
 * come from the JVM clock, which the reconciler also uses, so a skewed Docker VM clock cannot
 * affect the results.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "reconciler.schedule.cron=-")
class ReconcilerEngineTests {

	private static final UUID DEV_TENANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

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
	void convergesNewServiceAndReleasesTheLease() throws Exception {
		UUID serviceId = createService("converge");

		assertThat(reconciler.reconcile(serviceId)).isTrue();

		assertThat(status(serviceId)).isEqualTo("RUNNING");
		assertThat(observedGeneration(serviceId)).isEqualTo(1L);
		assertThat(jdbcTemplate.queryForObject("select url from services where id = ?", String.class, serviceId))
				.matches("http://converge-\\d+\\.fake\\.local");
		assertThat(lockedUntil(serviceId)).isNull();
		assertThat(leaseToken(serviceId)).isNull();
		assertThat(provider.observe(spec(serviceId)).deploymentComplete()).isTrue();
	}

	@Test
	void failedDeployIsRecordedBacksOffAndRecovers() throws Exception {
		UUID serviceId = createService("backoff");
		reconciler.reconcile(serviceId);
		deploy(serviceId, "nginx:1.28");
		provider.failNext(ProviderOperation.ENSURE_SERVICE);

		assertThat(reconciler.reconcile(serviceId)).isTrue();
		assertThat(status(serviceId)).isEqualTo("DEGRADED");
		assertThat(deploymentStatus(serviceId)).isEqualTo("FAILED");
		assertThat(attempts(serviceId)).isEqualTo(1);
		assertThat(lockedUntil(serviceId)).isAfter(Instant.now());
		assertThat(reconciler.reconcile(serviceId)).as("claim while backing off").isFalse();

		expireBackoff(serviceId);
		assertThat(reconciler.reconcile(serviceId)).isTrue();
		assertThat(status(serviceId)).isEqualTo("RUNNING");
		assertThat(deploymentStatus(serviceId)).isEqualTo("SUCCEEDED");
		assertThat(attempts(serviceId)).isZero();
		assertThat(lockedUntil(serviceId)).isNull();
	}

	@Test
	void backoffGrowsWithEachConsecutiveFailure() throws Exception {
		UUID serviceId = createService("backoff-growth");
		provider.failAlways(ProviderOperation.ENSURE_SERVICE);

		reconciler.reconcile(serviceId);
		Duration firstDelay = Duration.between(Instant.now(), lockedUntil(serviceId));
		expireBackoff(serviceId);
		reconciler.reconcile(serviceId);
		Duration secondDelay = Duration.between(Instant.now(), lockedUntil(serviceId));

		assertThat(attempts(serviceId)).isEqualTo(2);
		assertThat(secondDelay).isGreaterThan(firstDelay.plusSeconds(3));
	}

	@Test
	void persistentFailureDoesNotStallAPass() throws Exception {
		drainPendingWork();
		UUID serviceId = createService("stall");
		provider.failAlways(ProviderOperation.ENSURE_SERVICE);

		int reconciled = assertTimeoutPreemptively(Duration.ofSeconds(30), () -> reconciler.reconcilePending());

		assertThat(reconciled).isPositive();
		assertThat(attempts(serviceId)).isEqualTo(1);
		assertThat(status(serviceId)).isEqualTo("DEGRADED");
	}

	@Test
	void failedTeardownStaysDeletingAndIsRetried() throws Exception {
		UUID serviceId = createService("teardown");
		reconciler.reconcile(serviceId);
		delete(serviceId);
		provider.failNext(ProviderOperation.DELETE_SERVICE);

		assertThat(reconciler.reconcile(serviceId)).isTrue();
		assertThat(status(serviceId)).isEqualTo("DELETING");
		assertThat(provider.observe(spec(serviceId)).exists()).as("not redeployed").isTrue();

		expireBackoff(serviceId);
		assertThat(reconciler.reconcile(serviceId)).isTrue();
		assertThat(status(serviceId)).isEqualTo("DELETED");
		assertThat(provider.observe(spec(serviceId)).exists()).isFalse();
		assertThat(reconciler.reconcile(serviceId)).as("claim after deletion").isFalse();
	}

	@Test
	void liveLeaseOfAnotherReconcilerIsRespected() throws Exception {
		UUID serviceId = createService("leased");
		setLease(serviceId, UUID.randomUUID(), Instant.now().plusSeconds(60));

		assertThat(reconciler.reconcile(serviceId)).isFalse();

		assertThat(status(serviceId)).isEqualTo("PENDING");
		assertThat(provider.observe(spec(serviceId)).exists()).isFalse();
	}

	@Test
	void expiredLeaseOfCrashedReconcilerIsTakenOver() throws Exception {
		UUID serviceId = createService("crashed");
		setLease(serviceId, UUID.randomUUID(), Instant.now().minusSeconds(1));

		assertThat(reconciler.reconcile(serviceId)).isTrue();

		assertThat(status(serviceId)).isEqualTo("RUNNING");
		assertThat(leaseToken(serviceId)).isNull();
	}

	@Test
	void reconcilerThatLostItsLeaseDiscardsItsResult() throws Exception {
		UUID serviceId = createService("fenced");
		UUID takeoverToken = UUID.randomUUID();
		provider.interceptNext(ProviderOperation.ENSURE_SERVICE,
				() -> setLease(serviceId, takeoverToken, Instant.now().plusSeconds(60)));

		assertThat(reconciler.reconcile(serviceId)).isTrue();

		assertThat(status(serviceId)).isEqualTo("PENDING");
		assertThat(observedGeneration(serviceId)).isZero();
		assertThat(leaseToken(serviceId)).isEqualTo(takeoverToken);
	}

	@Test
	void deployRequestedDuringReconcileIsNotOverwritten() throws Exception {
		UUID serviceId = createService("concurrent-deploy");
		provider.interceptNext(ProviderOperation.ENSURE_SERVICE, () -> deploy(serviceId, "nginx:1.28"));

		assertThat(reconciler.reconcile(serviceId)).isTrue();

		assertThat(generation(serviceId)).isEqualTo(2L);
		assertThat(observedGeneration(serviceId)).isEqualTo(1L);
		assertThat(status(serviceId)).isEqualTo("DEPLOYING");
		assertThat(desiredImage(serviceId)).isEqualTo("nginx:1.28");

		assertThat(reconciler.reconcile(serviceId)).isTrue();
		assertThat(observedGeneration(serviceId)).isEqualTo(2L);
		assertThat(status(serviceId)).isEqualTo("RUNNING");
		assertThat(deploymentStatus(serviceId)).isEqualTo("SUCCEEDED");
	}

	private void drainPendingWork() {
		for (int pass = 0; pass < 10 && reconciler.reconcilePending() > 0; pass++) {
			// Leftover services either converge or start backing off, so this ends quickly.
		}
	}

	private UUID createService(String prefix) throws Exception {
		String name = prefix + "-" + System.currentTimeMillis();
		ResponseEntity<String> response = restTemplate.postForEntity(
				url("/services"),
				json("""
						{"name":"%s","image":"nginx:1.27","cpu":256,"memory":512,
						"port":8080,"healthCheckPath":"/health","replicas":1}
						""".formatted(name)),
				String.class);
		assertThat(response.getStatusCode().value()).isEqualTo(201);
		return UUID.fromString(objectMapper.readTree(response.getBody()).get("id").asText());
	}

	private void deploy(UUID serviceId, String image) {
		restTemplate.postForEntity(
				url("/services/" + serviceId + "/deploy"),
				json("""
						{"image":"%s","cpu":256,"memory":512,"port":8080,
						"healthCheckPath":"/health","replicas":1}
						""".formatted(image)),
				String.class);
	}

	private void delete(UUID serviceId) {
		restTemplate.exchange(url("/services/" + serviceId), HttpMethod.DELETE, null, String.class);
	}

	private void setLease(UUID serviceId, UUID leaseToken, Instant lockedUntil) {
		jdbcTemplate.update("update services set lease_token = ?, locked_until = ? where id = ?",
				leaseToken, Timestamp.from(lockedUntil), serviceId);
	}

	private void expireBackoff(UUID serviceId) {
		jdbcTemplate.update("update services set locked_until = ? where id = ?",
				Timestamp.from(Instant.now().minusSeconds(1)), serviceId);
	}

	private ServiceSpec spec(UUID serviceId) {
		return new ServiceSpec(serviceId, DEV_TENANT_ID, "spec", 8080, "/health");
	}

	private String status(UUID serviceId) {
		return jdbcTemplate.queryForObject("select status from services where id = ?", String.class, serviceId);
	}

	private Long generation(UUID serviceId) {
		return jdbcTemplate.queryForObject("select generation from services where id = ?", Long.class, serviceId);
	}

	private Long observedGeneration(UUID serviceId) {
		return jdbcTemplate.queryForObject(
				"select observed_generation from services where id = ?", Long.class, serviceId);
	}

	private Integer attempts(UUID serviceId) {
		return jdbcTemplate.queryForObject(
				"select reconcile_attempts from services where id = ?", Integer.class, serviceId);
	}

	private Instant lockedUntil(UUID serviceId) {
		Timestamp lockedUntil = jdbcTemplate.queryForObject(
				"select locked_until from services where id = ?", Timestamp.class, serviceId);
		return lockedUntil == null ? null : lockedUntil.toInstant();
	}

	private UUID leaseToken(UUID serviceId) {
		return jdbcTemplate.queryForObject("select lease_token from services where id = ?", UUID.class, serviceId);
	}

	private String desiredImage(UUID serviceId) {
		return jdbcTemplate.queryForObject("""
				select r.image from services s join revisions r on r.id = s.desired_revision_id
				where s.id = ?
				""", String.class, serviceId);
	}

	private String deploymentStatus(UUID serviceId) {
		return jdbcTemplate.queryForObject(
				"select status from deployments where service_id = ?", String.class, serviceId);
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
