package com.example.minipaas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.example.minipaas.domain.AddonRepository;
import com.example.minipaas.domain.AuditEventRepository;
import com.example.minipaas.domain.DeploymentRepository;
import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.RevisionRepository;
import com.example.minipaas.domain.ServiceRepository;
import com.example.minipaas.domain.TenantRepository;
import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.ObservedState;
import com.example.minipaas.provider.RoutingRef;
import com.example.minipaas.provider.ServiceSpec;
import com.example.minipaas.provider.TaskDefinitionRef;
import com.example.minipaas.provider.FakeComputeProvider;
import com.example.minipaas.provider.ProviderOperation;
import com.example.minipaas.provider.dashboards.DashboardProvider;
import com.example.minipaas.provider.dashboards.FakeDashboardProvider;
import com.example.minipaas.provider.secrets.SecretStore;
import com.example.minipaas.reconciler.ReconcilerEngine;
import com.example.minipaas.reconciler.ReconcilerGauges;
import com.example.minipaas.reconciler.ServiceDashboards;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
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
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Reconciler behaviour against the fake provider and a real Postgres. Scheduling is disabled so
 * that each test drives the reconciler explicitly. Times written to the database come from the
 * JVM clock, which the reconciler also uses, so a skewed Docker VM clock cannot affect results.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "reconciler.scheduling.enabled=false")
@Import(TestcontainersConfiguration.class)
class ReconcilerEngineTests {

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
	private ServiceRepository serviceRepository;

	@Autowired
	private AddonRepository addonRepository;

	@Autowired
	private RevisionRepository revisionRepository;

	@Autowired
	private DeploymentRepository deploymentRepository;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	private SecretStore secretStore;

	@Autowired
	private ServiceDashboards dashboards;

	@Autowired
	private AuditEventRepository auditEvents;

	@Autowired
	private TenantRepository tenantRepository;

	@Autowired
	private DashboardProvider dashboardProvider;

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

	// --- Converging and leases -------------------------------------------------------------

	@Test
	void convergesNewServiceAndReleasesTheLease() throws Exception {
		UUID serviceId = createService("converge");
		assertThat(deploymentStatus(serviceId)).as("creating a service deploys it").isEqualTo("PENDING");

		assertThat(reconciler.reconcile(serviceId)).isTrue();

		assertThat(status(serviceId)).isEqualTo("RUNNING");
		assertThat(observedGeneration(serviceId)).isEqualTo(1L);
		assertThat(deploymentStatus(serviceId)).isEqualTo("SUCCEEDED");
		assertThat(jdbcTemplate.queryForObject("select url from services where id = ?", String.class, serviceId))
				.matches("http://converge-\\d+\\.fake\\.local");
		assertThat(jdbcTemplate.queryForObject("select running_replicas from services where id = ?", Integer.class,
				serviceId)).isEqualTo(1);
		assertThat(lockedUntil(serviceId)).isNull();
		assertThat(leaseToken(serviceId)).isNull();
		assertThat(provider.runningRevision(serviceId)).isEqualTo(desiredRevisionId(serviceId).toString());
	}

	@Test
	void providerErrorIsRetriedWithBackoffWithoutFailingTheDeployment() throws Exception {
		UUID serviceId = createService("backoff");
		reconciler.reconcile(serviceId);
		deploy(serviceId, "nginx:1.28");
		provider.failNext(ProviderOperation.ENSURE_SERVICE);

		assertThat(reconciler.reconcile(serviceId)).isTrue();
		assertThat(status(serviceId)).isEqualTo("DEGRADED");
		assertThat(lastError(serviceId)).contains("ENSURE_SERVICE");
		assertThat(deploymentStatus(serviceId)).as("errors are retried, not final").isEqualTo("PENDING");
		assertThat(deploymentError(serviceId)).contains("ENSURE_SERVICE");
		assertThat(attempts(serviceId)).isEqualTo(1);
		assertThat(lockedUntil(serviceId)).isAfter(Instant.now());
		assertThat(reconciler.reconcile(serviceId)).as("claim while backing off").isFalse();

		expireLease(serviceId);
		assertThat(reconciler.reconcile(serviceId)).isTrue();
		assertThat(status(serviceId)).isEqualTo("RUNNING");
		assertThat(lastError(serviceId)).isNull();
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
		expireLease(serviceId);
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
	void liveLeaseOfAnotherReconcilerIsRespected() throws Exception {
		UUID serviceId = createService("leased");
		setLease(serviceId, UUID.randomUUID(), Instant.now().plusSeconds(60));

		assertThat(reconciler.reconcile(serviceId)).isFalse();

		assertThat(status(serviceId)).isEqualTo("PENDING");
		assertThat(provider.runningRevision(serviceId)).isNull();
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
		assertThat(deploymentStatus(serviceId)).isEqualTo("PENDING");
		assertThat(leaseToken(serviceId)).isEqualTo(takeoverToken);
	}

	@Test
	void reconcilerThatLostItsLeaseStopsBeforeChangingTheProvider() throws Exception {
		UUID serviceId = createService("fenced-early");
		UUID takeoverToken = UUID.randomUUID();
		provider.interceptNext(ProviderOperation.ENSURE_TASK_DEFINITION,
				() -> setLease(serviceId, takeoverToken, Instant.now().plusSeconds(60)));

		assertThat(reconciler.reconcile(serviceId)).isTrue();

		assertThat(provider.hasRouting(serviceId)).as("routing created after the lease was lost").isFalse();
		assertThat(provider.rollouts(serviceId)).as("service created after the lease was lost").isZero();
		assertThat(leaseToken(serviceId)).isEqualTo(takeoverToken);
		assertThat(attempts(serviceId)).as("losing a lease is not a failure").isZero();
		assertThat(lastError(serviceId)).isNull();
	}

	/**
	 * Seen on AWS: a resync stalled on network timeouts past its lease while the service was
	 * deleted and another control plane instance tore it down. The stale resync must not bring the
	 * ECS service back.
	 */
	@Test
	void staleReconcilerDoesNotRecreateAServiceTornDownMeanwhile() throws Exception {
		UUID serviceId = createService("stale-resync");
		reconciler.reconcile(serviceId);
		assertThat(status(serviceId)).isEqualTo("RUNNING");
		ReconcilerEngine otherInstance = engine(provider);

		provider.interceptNext(ProviderOperation.ENSURE_TASK_DEFINITION, () -> {
			delete(serviceId);
			expireLease(serviceId);
			assertThat(otherInstance.reconcile(serviceId)).isTrue();
		});
		assertThat(reconciler.reconcile(serviceId)).isTrue();

		assertThat(status(serviceId)).isEqualTo("DELETED");
		assertThat(provider.runningRevision(serviceId)).as("ECS service recreated").isNull();
		assertThat(provider.hasRouting(serviceId)).as("routing recreated").isFalse();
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
		assertThat(firstDeployment(serviceId, "status")).isEqualTo("FAILED");
		assertThat(firstDeployment(serviceId, "error")).startsWith("Superseded by deployment");

		assertThat(reconciler.reconcile(serviceId)).isTrue();
		assertThat(observedGeneration(serviceId)).isEqualTo(2L);
		assertThat(status(serviceId)).isEqualTo("RUNNING");
		assertThat(deploymentStatus(serviceId)).isEqualTo("SUCCEEDED");
	}

	// --- Deployment tracking (Day 7) -------------------------------------------------------

	@Test
	void rolloutInProgressIsWatchedWithoutCountingAsAFailure() throws Exception {
		UUID serviceId = createService("rollout");
		provider.setRolloutObserves(2);

		reconciler.reconcile(serviceId);
		assertThat(status(serviceId)).isEqualTo("DEPLOYING");
		assertThat(deploymentStatus(serviceId)).isEqualTo("IN_PROGRESS");
		assertThat(attempts(serviceId)).isZero();
		assertThat(lockedUntil(serviceId)).as("looked at again shortly")
				.isBetween(Instant.now().plusSeconds(5), Instant.now().plusSeconds(15));
		assertThat(reconciler.reconcile(serviceId)).as("not before the check interval").isFalse();

		expireLease(serviceId);
		reconciler.reconcile(serviceId);
		assertThat(deploymentStatus(serviceId)).isEqualTo("IN_PROGRESS");

		expireLease(serviceId);
		reconciler.reconcile(serviceId);
		assertThat(deploymentStatus(serviceId)).isEqualTo("SUCCEEDED");
		assertThat(status(serviceId)).isEqualTo("RUNNING");
		assertThat(provider.rollouts(serviceId)).as("pushed once, then only watched").isEqualTo(1);
	}

	@Test
	void brokenImageFailsTheDeploymentAndThePreviousRevisionKeepsServing() throws Exception {
		UUID serviceId = createService("broken");
		reconciler.reconcile(serviceId);
		UUID goodRevision = desiredRevisionId(serviceId);
		deploy(serviceId, "nginx:does-not-exist");
		provider.failNextRollout("ECS deployment circuit breaker: tasks failed to start.");

		reconciler.reconcile(serviceId);

		assertThat(deploymentStatus(serviceId)).isEqualTo("FAILED");
		assertThat(deploymentError(serviceId)).contains("circuit breaker");
		assertThat(status(serviceId)).isEqualTo("DEGRADED");
		assertThat(lastError(serviceId)).contains("circuit breaker");
		assertThat(observedGeneration(serviceId)).as("the failed generation is not retried").isEqualTo(2L);
		assertThat(attempts(serviceId)).isZero();
		assertThat(provider.runningRevision(serviceId)).isEqualTo(goodRevision.toString());

		JsonNode conditions = conditions(serviceId);
		assertThat(condition(conditions, "Progressing")).isEqualTo("False/DeploymentFailed");
		assertThat(condition(conditions, "Available")).isEqualTo("True/TasksRunning");
		assertThat(condition(conditions, "Degraded")).isEqualTo("True/DeploymentFailed");

		// A resync keeps the previous revision running and never pushes the broken one again.
		reconciler.reconcile(serviceId);
		reconciler.reconcile(serviceId);
		assertThat(provider.rollouts(serviceId)).isEqualTo(2);
		assertThat(provider.runningRevision(serviceId)).isEqualTo(goodRevision.toString());
		assertThat(deploymentStatus(serviceId)).isEqualTo("FAILED");

		// Deploying a fixed revision is the way forward.
		deploy(serviceId, "nginx:1.28");
		reconciler.reconcile(serviceId);
		assertThat(status(serviceId)).isEqualTo("RUNNING");
		assertThat(lastError(serviceId)).isNull();
		assertThat(condition(conditions(serviceId), "Degraded")).isEqualTo("False/AsExpected");
	}

	@Test
	void rollbackNoticedWhileWatchingFailsTheDeployment() throws Exception {
		UUID serviceId = createService("rolled-back");
		reconciler.reconcile(serviceId);
		UUID goodRevision = desiredRevisionId(serviceId);
		provider.setRolloutObserves(5);
		deploy(serviceId, "nginx:1.28");
		reconciler.reconcile(serviceId);
		assertThat(deploymentStatus(serviceId)).isEqualTo("IN_PROGRESS");

		// ECS rolls back and the failed deployment drains before the reconciler looks again.
		provider.rollBack(serviceId, "tasks failed health checks");
		provider.forgetFailedRollouts();
		expireLease(serviceId);
		reconciler.reconcile(serviceId);

		assertThat(deploymentStatus(serviceId)).isEqualTo("FAILED");
		assertThat(deploymentError(serviceId)).startsWith("Rollout was rolled back");
		assertThat(status(serviceId)).isEqualTo("DEGRADED");
		assertThat(provider.runningRevision(serviceId)).isEqualTo(goodRevision.toString());
	}

	@Test
	void failedFirstDeploymentIsNotRetried() throws Exception {
		UUID serviceId = createService("first-broken");
		provider.failNextRollout("tasks failed to start");

		reconciler.reconcile(serviceId);
		assertThat(deploymentStatus(serviceId)).isEqualTo("FAILED");
		assertThat(status(serviceId)).isEqualTo("DEGRADED");

		reconciler.reconcile(serviceId);
		assertThat(provider.rollouts(serviceId)).as("nothing to keep serving, so only observed").isEqualTo(1);
		assertThat(condition(conditions(serviceId), "Available")).isEqualTo("False/NoTasksRunning");
	}

	@Test
	void newServiceReportsPendingConditions() throws Exception {
		UUID serviceId = createService("conditions");

		JsonNode conditions = conditions(serviceId);

		assertThat(condition(conditions, "Progressing")).isEqualTo("True/DeploymentPending");
		assertThat(condition(conditions, "Available")).isEqualTo("Unknown/NotObserved");
		assertThat(condition(conditions, "Degraded")).isEqualTo("False/AsExpected");
	}

	// --- Deletion and drift (Day 8) --------------------------------------------------------

	@Test
	void teardownIsCheckedUntilTheProviderIsDone() throws Exception {
		UUID serviceId = createService("teardown-steps");
		reconciler.reconcile(serviceId);
		provider.setDeletionSteps(2);
		delete(serviceId);

		reconciler.reconcile(serviceId);
		assertThat(status(serviceId)).isEqualTo("DELETING");
		assertThat(attempts(serviceId)).as("waiting is not failing").isZero();
		assertThat(provider.runningRevision(serviceId)).isNull();
		assertThat(provider.hasRouting(serviceId)).isTrue();
		JsonNode conditions = conditions(serviceId);
		assertThat(condition(conditions, "Progressing")).isEqualTo("True/Deleting");
		assertThat(condition(conditions, "Available")).isEqualTo("False/Deleting");
		assertThat(condition(conditions, "Degraded")).isEqualTo("False/AsExpected");

		expireLease(serviceId);
		reconciler.reconcile(serviceId);
		assertThat(status(serviceId)).isEqualTo("DELETING");

		expireLease(serviceId);
		reconciler.reconcile(serviceId);
		assertThat(status(serviceId)).isEqualTo("DELETED");
		assertThat(provider.hasRouting(serviceId)).isFalse();
		assertThat(reconciler.reconcile(serviceId)).as("claim after deletion").isFalse();
	}

	@Test
	void failedTeardownStaysDeletingAndIsRetried() throws Exception {
		UUID serviceId = createService("teardown");
		reconciler.reconcile(serviceId);
		delete(serviceId);
		provider.failNext(ProviderOperation.DELETE_SERVICE);

		assertThat(reconciler.reconcile(serviceId)).isTrue();
		assertThat(status(serviceId)).isEqualTo("DELETING");
		assertThat(lastError(serviceId)).contains("DELETE_SERVICE");
		assertThat(condition(conditions(serviceId), "Degraded")).isEqualTo("True/TeardownError");
		assertThat(provider.runningRevision(serviceId)).as("not redeployed").isNotNull();

		expireLease(serviceId);
		assertThat(reconciler.reconcile(serviceId)).isTrue();
		assertThat(status(serviceId)).isEqualTo("DELETED");
		assertThat(provider.runningRevision(serviceId)).isNull();
	}

	@Test
	void serviceDeletedByHandIsRestored() throws Exception {
		UUID serviceId = createService("drift");
		reconciler.reconcile(serviceId);
		provider.deleteExternally(serviceId);
		provider.setRolloutObserves(1);

		reconciler.reconcile(serviceId);
		assertThat(provider.runningRevision(serviceId)).isEqualTo(desiredRevisionId(serviceId).toString());
		assertThat(status(serviceId)).isEqualTo("DEPLOYING");
		assertThat(condition(conditions(serviceId), "Progressing")).isEqualTo("True/Restoring");
		assertThat(deploymentStatus(serviceId)).as("drift repair is not a new deployment").isEqualTo("SUCCEEDED");

		expireLease(serviceId);
		reconciler.reconcile(serviceId);
		assertThat(status(serviceId)).isEqualTo("RUNNING");
	}

	@Test
	void serviceDeletedByHandDuringARolloutIsRecreated() throws Exception {
		UUID serviceId = createService("drift-rollout");
		provider.setRolloutObserves(1);
		reconciler.reconcile(serviceId);
		assertThat(deploymentStatus(serviceId)).isEqualTo("IN_PROGRESS");
		provider.deleteExternally(serviceId);

		expireLease(serviceId);
		reconciler.reconcile(serviceId);
		assertThat(provider.runningRevision(serviceId)).isNotNull();
		assertThat(deploymentStatus(serviceId)).isEqualTo("IN_PROGRESS");

		expireLease(serviceId);
		reconciler.reconcile(serviceId);
		assertThat(deploymentStatus(serviceId)).isEqualTo("SUCCEEDED");
	}

	// --- Metrics ---------------------------------------------------------------------------

	@Test
	void deploymentsAndReconcilesAreMeasured() throws Exception {
		MeterRegistry meters = new SimpleMeterRegistry();
		ReconcilerEngine measured = engine(provider, meters);
		UUID serviceId = createService("metered");

		measured.reconcile(serviceId);
		deploy(serviceId, "nginx:1.28");
		provider.failNextRollout("CannotPullContainerError: image not found");
		measured.reconcile(serviceId);
		watchUntilFinished(measured, serviceId);

		assertThat(meters.get("deployments.finished").tags("kind", "create", "result", "succeeded").counter().count())
				.isEqualTo(1);
		assertThat(meters.get("deployments.finished").tags("kind", "deploy", "result", "failed").counter().count())
				.isEqualTo(1);
		assertThat(meters.get("deployments.duration").tags("kind", "create").timer().count()).isEqualTo(1);
		assertThat(meters.get("reconciler.reconcile").tags("mode", "deploy", "result", "success").timer().count())
				.isEqualTo(2);

		measured.reconcilePending();
		assertThat(meters.get("reconciler.pass").tag("loop", "pending").timer().count()).isEqualTo(1);
	}

	@Test
	void providerFailuresAreCountedAndThrottlingIsToldApart() throws Exception {
		MeterRegistry meters = new SimpleMeterRegistry();
		ReconcilerEngine measured = engine(provider, meters);
		UUID serviceId = createService("throttled");
		provider.failNext(ProviderOperation.ENSURE_SERVICE);

		measured.reconcile(serviceId);

		assertThat(meters.get("provider.failures").tags("operation", "ENSURE_SERVICE", "throttled", "false")
				.counter().count()).isEqualTo(1);
		assertThat(ReconcilerEngine.isThrottling("UPDATE_SERVICE failed: ThrottlingException: Rate exceeded")).isTrue();
		assertThat(ReconcilerEngine.isThrottling("ENSURE_SERVICE failed: AccessDeniedException")).isFalse();
	}

	@Test
	void gaugesReportQueueDepthAndStalledRollouts() throws Exception {
		MeterRegistry meters = new SimpleMeterRegistry();
		ReconcilerGauges gauges = new ReconcilerGauges(serviceRepository, deploymentRepository, meters);
		gauges.refresh();
		double queued = meters.get("reconciler.queue.depth").gauge().value();
		double stalled = meters.get("reconciler.deployments.stalled").gauge().value();

		UUID serviceId = createService("gauged");
		jdbcTemplate.update("update deployments set created_at = now() - interval '1 hour' where service_id = ?",
				serviceId);
		gauges.refresh();

		assertThat(meters.get("reconciler.queue.depth").gauge().value()).isEqualTo(queued + 1);
		assertThat(meters.get("reconciler.deployments.stalled").gauge().value()).isEqualTo(stalled + 1);
		assertThat(meters.get("platform.services").tag("status", "pending").gauge().value()).isPositive();
		assertThat(meters.get("platform.service.replicas.desired").tag("service_id", serviceId.toString())
				.gauge().value()).isEqualTo(1);
		assertThat(meters.get("platform.service.revision.desired").tag("service_id", serviceId.toString())
				.gauge().value()).isEqualTo(1);
		assertThat(meters.find("platform.service.revision.live").tag("service_id", serviceId.toString()).gauge())
				.as("no successful deployment yet").isNull();

		reconciler.reconcile(serviceId);
		gauges.refresh();
		assertThat(meters.get("platform.service.revision.live").tag("service_id", serviceId.toString())
				.gauge().value()).isEqualTo(1);
		assertThat(meters.get("platform.service.replicas.running").tag("service_id", serviceId.toString())
				.gauge().value()).isEqualTo(1);
	}

	// --- Dashboards ------------------------------------------------------------------------

	@Test
	void deployingCreatesTheDashboardInTheTenantsFolderAndTeardownDeletesIt() throws Exception {
		FakeDashboardProvider fake = (FakeDashboardProvider) dashboardProvider;
		UUID serviceId = createService("dashboard");

		reconciler.reconcile(serviceId);

		assertThat(fake.dashboard(serviceId)).hasValueSatisfying(spec -> {
			assertThat(spec.tenantName()).isEqualTo("dev");
			assertThat(spec.serviceName()).startsWith("dashboard-");
		});

		restTemplate.delete("http://localhost:" + port + "/services/" + serviceId);
		for (int i = 0; i < 5 && fake.dashboard(serviceId).isPresent(); i++) {
			expireLease(serviceId);
			reconciler.reconcile(serviceId);
		}
		assertThat(fake.dashboard(serviceId)).isEmpty();
	}

	@Test
	void aGrafanaOutageNeverFailsADeployment() throws Exception {
		FakeDashboardProvider fake = (FakeDashboardProvider) dashboardProvider;
		MeterRegistry meters = new SimpleMeterRegistry();
		ReconcilerEngine measured = new ReconcilerEngine(serviceRepository, addonRepository, revisionRepository, deploymentRepository,
				provider, secretStore, new ServiceDashboards(fake, tenantRepository, meters), auditEvents, transactionManager,
				meters);
		UUID serviceId = createService("grafana-down");
		fake.failNext();

		measured.reconcile(serviceId);

		assertThat(status(serviceId)).isEqualTo("RUNNING");
		assertThat(deploymentStatus(serviceId)).isEqualTo("SUCCEEDED");
		assertThat(fake.dashboard(serviceId)).isEmpty();
		assertThat(meters.get("dashboards.failures").tag("operation", "ensure").counter().count()).isEqualTo(1);
	}

	@Test
	void theAuditLogRecordsWhatUsersAskedForAndWhatTheReconcilerConcluded() throws Exception {
		UUID serviceId = createService("audited");
		reconciler.reconcile(serviceId);

		deploy(serviceId, "nginx:does-not-exist");
		provider.failNextRollout("ECS deployment circuit breaker: tasks failed to start.");
		reconciler.reconcile(serviceId);

		deploy(serviceId, "nginx:1.28");
		reconciler.reconcile(serviceId);

		provider.deleteExternally(serviceId);
		provider.setRolloutObserves(1);
		reconciler.reconcile(serviceId);
		expireLease(serviceId);
		reconciler.reconcile(serviceId);
		assertThat(status(serviceId)).isEqualTo("RUNNING");

		delete(serviceId);
		expireLease(serviceId);
		reconciler.reconcile(serviceId);
		assertThat(status(serviceId)).isEqualTo("DELETED");

		List<String> entries = jdbcTemplate.queryForList("""
				select actor || ' ' || action from audit_events
				where service_id = ? order by occurred_at, id""", String.class, serviceId);
		assertThat(entries).containsExactly(
				"developer service.create",
				"reconciler deployment.succeeded",
				"developer service.deploy",
				"reconciler deployment.failed",
				"developer service.deploy",
				"reconciler deployment.succeeded",
				"reconciler service.drift_corrected",
				"developer service.delete",
				"reconciler service.deleted");
		assertThat(jdbcTemplate.queryForObject("""
				select details ->> 'error' from audit_events
				where service_id = ? and action = 'deployment.failed'""", String.class, serviceId))
				.contains("circuit breaker");
	}

	private void watchUntilFinished(ReconcilerEngine engine, UUID serviceId) {
		for (int i = 0; i < 10; i++) {
			String status = deploymentStatus(serviceId);
			if (!"PENDING".equals(status) && !"IN_PROGRESS".equals(status)) {
				return;
			}
			expireLease(serviceId);
			engine.reconcile(serviceId);
		}
	}

	// --- Several control plane instances ---------------------------------------------------

	@Test
	void twoReconcilersNeverWorkOnTheSameServiceAtOnce() throws Exception {
		List<UUID> serviceIds = new ArrayList<>();
		for (int i = 0; i < 12; i++) {
			serviceIds.add(createService("pair" + i));
		}
		ConcurrencyCheckingProvider checked = new ConcurrencyCheckingProvider(provider);
		List<ReconcilerEngine> engines = List.of(engine(checked), engine(checked));
		ExecutorService pool = Executors.newFixedThreadPool(engines.size());
		CountDownLatch start = new CountDownLatch(1);
		try {
			List<Future<?>> runs = new ArrayList<>();
			for (ReconcilerEngine engine : engines) {
				runs.add(pool.submit(() -> {
					start.await();
					for (int round = 0; round < 3; round++) {
						serviceIds.forEach(engine::reconcile);
					}
					return null;
				}));
			}
			start.countDown();
			for (Future<?> run : runs) {
				run.get(60, TimeUnit.SECONDS);
			}
		} finally {
			pool.shutdownNow();
		}

		assertThat(checked.overlaps.get()).as("services worked on by both reconcilers at once").isZero();
		assertThat(checked.calls.get()).as("both reconcilers did work").isGreaterThan(serviceIds.size());
		for (UUID serviceId : serviceIds) {
			assertThat(status(serviceId)).isEqualTo("RUNNING");
			assertThat(provider.rollouts(serviceId)).isEqualTo(1);
		}
	}

	private ReconcilerEngine engine(ComputeProvider computeProvider) {
		return engine(computeProvider, new SimpleMeterRegistry());
	}

	private ReconcilerEngine engine(ComputeProvider computeProvider, MeterRegistry meters) {
		return new ReconcilerEngine(serviceRepository, addonRepository, revisionRepository, deploymentRepository, computeProvider,
				secretStore, dashboards, auditEvents, transactionManager, meters);
	}

	/**
	 * Counts provider calls that arrive for a service while another call for the same service is
	 * still running. Each call is slowed down to widen the window for such overlaps.
	 */
	private static final class ConcurrencyCheckingProvider implements ComputeProvider {

		private final ComputeProvider delegate;
		private final Set<UUID> busy = ConcurrentHashMap.newKeySet();
		private final AtomicInteger overlaps = new AtomicInteger();
		private final AtomicInteger calls = new AtomicInteger();

		ConcurrencyCheckingProvider(ComputeProvider delegate) {
			this.delegate = delegate;
		}

		@Override
		public TaskDefinitionRef ensureTaskDefinition(ServiceSpec spec, Revision revision) {
			return checked(spec, () -> delegate.ensureTaskDefinition(spec, revision));
		}

		@Override
		public RoutingRef ensureRouting(ServiceSpec spec) {
			return checked(spec, () -> delegate.ensureRouting(spec));
		}

		@Override
		public void ensureService(ServiceSpec spec, TaskDefinitionRef taskDefinition, RoutingRef routing, int replicas) {
			checked(spec, () -> {
				delegate.ensureService(spec, taskDefinition, routing, replicas);
				return null;
			});
		}

		@Override
		public ObservedState observe(ServiceSpec spec, TaskDefinitionRef expected) {
			return checked(spec, () -> delegate.observe(spec, expected));
		}

		@Override
		public boolean deleteService(ServiceSpec spec) {
			return checked(spec, () -> delegate.deleteService(spec));
		}

		private <T> T checked(ServiceSpec spec, Supplier<T> call) {
			calls.incrementAndGet();
			if (!busy.add(spec.serviceId())) {
				overlaps.incrementAndGet();
				return call.get();
			}
			try {
				Thread.sleep(5);
				return call.get();
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(interrupted);
			} finally {
				busy.remove(spec.serviceId());
			}
		}
	}

	// --- Helpers ---------------------------------------------------------------------------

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
		ResponseEntity<String> response = restTemplate.postForEntity(
				url("/services/" + serviceId + "/deploy"),
				json("""
						{"image":"%s","cpu":256,"memory":512,"port":8080,
						"healthCheckPath":"/health","replicas":1}
						""".formatted(image)),
				String.class);
		assertThat(response.getStatusCode().is2xxSuccessful()).as(response.getBody()).isTrue();
	}

	private void delete(UUID serviceId) {
		restTemplate.exchange(url("/services/" + serviceId), HttpMethod.DELETE, null, String.class);
	}

	private JsonNode conditions(UUID serviceId) throws Exception {
		String body = restTemplate.getForObject(url("/services/" + serviceId), String.class);
		return objectMapper.readTree(body).get("conditions");
	}

	private static String condition(JsonNode conditions, String type) {
		for (JsonNode condition : conditions) {
			if (type.equals(condition.get("type").asText())) {
				return condition.get("status").asText() + "/" + condition.get("reason").asText();
			}
		}
		throw new AssertionError("no condition " + type + " in " + conditions);
	}

	private void setLease(UUID serviceId, UUID leaseToken, Instant lockedUntil) {
		jdbcTemplate.update("update services set lease_token = ?, locked_until = ? where id = ?",
				leaseToken, Timestamp.from(lockedUntil), serviceId);
	}

	private void expireLease(UUID serviceId) {
		jdbcTemplate.update("update services set locked_until = ? where id = ?",
				Timestamp.from(Instant.now().minusSeconds(1)), serviceId);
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

	private UUID desiredRevisionId(UUID serviceId) {
		return jdbcTemplate.queryForObject(
				"select desired_revision_id from services where id = ?", UUID.class, serviceId);
	}

	private String desiredImage(UUID serviceId) {
		return jdbcTemplate.queryForObject("""
				select r.image from services s join revisions r on r.id = s.desired_revision_id
				where s.id = ?
				""", String.class, serviceId);
	}

	private String deploymentStatus(UUID serviceId) {
		return latestDeployment(serviceId, "status");
	}

	private String deploymentError(UUID serviceId) {
		return latestDeployment(serviceId, "error");
	}

	private String latestDeployment(UUID serviceId, String column) {
		return jdbcTemplate.queryForObject(
				"select " + column + " from deployments where service_id = ? order by created_at desc limit 1",
				String.class, serviceId);
	}

	private String firstDeployment(UUID serviceId, String column) {
		return jdbcTemplate.queryForObject(
				"select " + column + " from deployments where service_id = ? order by created_at limit 1",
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
