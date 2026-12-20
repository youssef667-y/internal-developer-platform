package com.example.minipaas;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.FakeComputeProvider;
import com.example.minipaas.provider.database.DatabaseProvider;
import com.example.minipaas.provider.database.FakeDatabaseProvider;
import com.example.minipaas.reconciler.AddonReconcilerEngine;
import com.example.minipaas.reconciler.ReconcilerEngine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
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
 * Applications and the PostgreSQL add-on (ADR 0021), against the fake providers and a real
 * Postgres: dependency order, wiring, reverse-order deletion with a final snapshot, and a lost
 * database that is reported rather than recreated.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "reconciler.scheduling.enabled=false")
@Import(TestcontainersConfiguration.class)
class ApplicationsAndAddonsTests {

	@LocalServerPort
	private int port;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private ReconcilerEngine services;

	@Autowired
	private AddonReconcilerEngine addons;

	@Autowired
	private ComputeProvider computeProvider;

	@Autowired
	private DatabaseProvider databaseProvider;

	private final TestRestTemplate restTemplate = new TestRestTemplate();
	private FakeComputeProvider compute;
	private FakeDatabaseProvider databases;

	@BeforeEach
	void setUp() {
		compute = (FakeComputeProvider) computeProvider;
		databases = (FakeDatabaseProvider) databaseProvider;
		compute.clearFailures();
		databases.setCreateObservations(0);
		databases.setDeleteObservations(0);
	}

	/** The quota counts live add-ons of the team; each test starts without any. */
	@AfterEach
	void forgetAddons() {
		jdbcTemplate.update("""
				update addons set status = 'DELETED', final_snapshot_name = coalesce(final_snapshot_name, 'test')
				where status <> 'DELETED'
				""");
		databases.setCreateObservations(0);
	}

	@Test
	void aServiceThatNeedsADatabaseWaitsForItThenGetsItsConnectionString() throws Exception {
		databases.setCreateObservations(2);
		UUID app = createApplication("shop");
		UUID db = createAddon(app, "db");
		UUID api = createService(app, "api", """
				[{"addon":"db"}]""");

		assertThat(addonStatus(db)).isEqualTo("CREATING");
		assertThat(services.reconcile(api)).isTrue();
		assertThat(deploymentStatus(api)).as("nothing moves before the database exists").isEqualTo("PENDING");
		assertThat(compute.rollouts(api)).isZero();
		assertThat(condition(get("/services/" + api).get("conditions"), "Progressing"))
				.isEqualTo("True/WaitingForAddons: Waiting for add-on " + name("db") + " (CREATING)");
		JsonNode application = get("/applications/" + app);
		assertThat(application.get("state").asText()).isEqualTo("PROGRESSING");
		assertThat(condition(application.get("conditions"), "Ready")).startsWith("False/");

		reconcileAddon(db);
		assertThat(addonStatus(db)).isEqualTo("CREATING");
		reconcileAddon(db);
		reconcileAddon(db);
		assertThat(addonStatus(db)).isEqualTo("AVAILABLE");
		JsonNode addon = get("/addons/" + db);
		assertThat(addon.get("endpoint").asText()).endsWith(".fake-rds.local:5432");
		assertThat(addon.toString()).doesNotContain("fake:secret").doesNotContain("sg-fake");

		expireLease("services", api);
		services.reconcile(api);
		assertThat(serviceStatus(api)).isEqualTo("RUNNING");
		assertThat(compute.addonsOf(api)).singleElement().satisfies(binding -> {
			assertThat(binding.envName()).isEqualTo("DATABASE_URL");
			assertThat(binding.connectionSecretRef()).endsWith("/addons/" + db + ":url::");
			assertThat(binding.clientSecurityGroupRef()).startsWith("sg-fake-");
		});
		assertThat(databases.connectionString(db)).startsWith("postgresql://app:").endsWith("/app_" + name("db").replace('-', '_') + "?sslmode=require");

		application = get("/applications/" + app);
		assertThat(application.get("state").asText()).isEqualTo("READY");
		assertThat(condition(application.get("conditions"), "Ready")).isEqualTo("True/AllComponentsReady");
		JsonNode component = application.get("components").get(0);
		assertThat(component.get("name").asText()).isEqualTo(name("api"));
		assertThat(component.get("needs").get(0).get("addon").asText()).isEqualTo(name("db"));
		assertThat(component.get("needs").get(0).get("env").asText()).isEqualTo("DATABASE_URL");
	}

	@Test
	void deletingTheApplicationRemovesServicesFirstAndKeepsAFinalSnapshot() throws Exception {
		UUID app = createApplication("delete");
		UUID db = createAddon(app, "db");
		reconcileAddon(db);
		UUID api = createService(app, "api", """
				[{"addon":"db"}]""");
		services.reconcile(api);
		assertThat(serviceStatus(api)).isEqualTo("RUNNING");
		String appName = get("/applications/" + app).get("name").asText();

		ResponseEntity<String> unconfirmed = restTemplate.exchange(url("/applications/" + app), HttpMethod.DELETE,
				null, String.class);
		assertThat(unconfirmed.getStatusCode().value()).isEqualTo(400);
		assertThat(unconfirmed.getBody()).contains("CONFIRMATION_REQUIRED");
		assertThat(serviceStatus(api)).isEqualTo("RUNNING");

		ResponseEntity<String> deleted = restTemplate.exchange(url("/applications/" + app + "?confirm=" + appName),
				HttpMethod.DELETE, null, String.class);
		assertThat(deleted.getStatusCode().value()).isEqualTo(202);
		assertThat(serviceStatus(api)).isEqualTo("DELETING");
		assertThat(addonStatus(db)).isEqualTo("DELETING");
		String snapshot = get("/addons/" + db).get("finalSnapshot").asText();
		assertThat(snapshot).startsWith("paas-" + name("db") + "-").contains("-final-");

		reconcileAddon(db);
		assertThat(addonStatus(db)).as("the database outlives the service that needs it").isEqualTo("DELETING");
		assertThat(databases.exists(db)).isTrue();

		services.reconcile(api);
		assertThat(serviceStatus(api)).isEqualTo("DELETED");
		reconcileAddon(db);
		assertThat(addonStatus(db)).isEqualTo("DELETED");
		assertThat(databases.exists(db)).isFalse();
		assertThat(databases.snapshots()).contains(snapshot);

		addons.finishDeletedApplications();
		assertThat(jdbcTemplate.queryForObject("select status from applications where id = ?", String.class, app))
				.isEqualTo("DELETED");
		JsonNode kept = get("/applications/" + app).get("finalSnapshots");
		assertThat(kept).hasSize(1);
		assertThat(kept.get(0).get("addon").asText()).isEqualTo(name("db"));
		assertThat(kept.get(0).get("snapshot").asText()).isEqualTo(snapshot);
		assertThat(kept.get(0).get("taken").asBoolean()).isTrue();
		assertThat(auditActions(app)).contains("application.delete", "addon.delete", "addon.deleted",
				"application.deleted");
		assertThat(jdbcTemplate.queryForObject("""
				select details->>'finalSnapshot' from audit_events where addon_id = ? and action = 'addon.deleted'
				""", String.class, db)).isEqualTo(snapshot);
	}

	@Test
	void anAddonThatALiveServiceNeedsCannotBeDeletedOnItsOwn() throws Exception {
		UUID app = createApplication("in-use");
		UUID db = createAddon(app, "db");
		reconcileAddon(db);
		UUID api = createService(app, "api", """
				[{"addon":"db"}]""");

		ResponseEntity<String> refused = restTemplate.exchange(url("/addons/" + db + "?confirm=" + name("db")),
				HttpMethod.DELETE, null, String.class);
		assertThat(refused.getStatusCode().value()).isEqualTo(409);
		assertThat(refused.getBody()).contains("ADDON_IN_USE").contains(name("api"));

		ResponseEntity<String> deployed = restTemplate.postForEntity(url("/services/" + api + "/deploy"),
				json("{\"needs\":[]}"), String.class);
		assertThat(deployed.getStatusCode().value()).as(deployed.getBody()).isEqualTo(202);
		ResponseEntity<String> accepted = restTemplate.exchange(url("/addons/" + db + "?confirm=" + name("db")),
				HttpMethod.DELETE, null, String.class);
		assertThat(accepted.getStatusCode().value()).isEqualTo(202);

		ResponseEntity<String> rollback = restTemplate.postForEntity(url("/services/" + api + "/rollback"),
				json("{\"revisionId\":\"" + revisionId(api, 1) + "\"}"), String.class);
		assertThat(rollback.getStatusCode().value()).as("revision 1 needs the deleted database").isEqualTo(409);
		assertThat(rollback.getBody()).contains("ADDON_DELETED");
	}

	@Test
	void aDatabaseThatDisappearsIsReportedAndNeverRecreatedEmpty() throws Exception {
		UUID app = createApplication("lost");
		UUID db = createAddon(app, "db");
		reconcileAddon(db);
		assertThat(addonStatus(db)).isEqualTo("AVAILABLE");

		databases.loseInstance(db);
		reconcileAddon(db);

		assertThat(addonStatus(db)).isEqualTo("DEGRADED");
		assertThat(databases.exists(db)).isFalse();
		assertThat(databases.instancesCreated(db)).isEqualTo(1);
		JsonNode application = get("/applications/" + app);
		assertThat(application.get("state").asText()).isEqualTo("DEGRADED");
		assertThat(condition(application.get("conditions"), "Degraded"))
				.startsWith("True/ComponentsFailing: " + name("db") + " (The database instance no longer exists");
		assertThat(auditActions(app)).contains("addon.lost");
	}

	@Test
	void aFailedCreationIsRetriedAndItsDependentsKeepWaiting() throws Exception {
		UUID app = createApplication("retry");
		databases.failNext(com.example.minipaas.provider.ProviderOperation.ENSURE_DATABASE, 1);
		UUID db = createAddon(app, "db");
		UUID api = createService(app, "api", """
				[{"addon":"db"}]""");

		reconcileAddon(db);
		assertThat(addonStatus(db)).isEqualTo("DEGRADED");
		assertThat(jdbcTemplate.queryForObject("select reconcile_attempts from addons where id = ?", Integer.class, db))
				.isEqualTo(1);
		services.reconcile(api);
		assertThat(deploymentStatus(api)).isEqualTo("PENDING");

		reconcileAddon(db);
		assertThat(addonStatus(db)).isEqualTo("AVAILABLE");
		assertThat(get("/addons/" + db).get("message").isNull()).isTrue();
	}

	@Test
	void needsAreChecked() throws Exception {
		UUID app = createApplication("needs");
		UUID db = createAddon(app, "db");
		UUID other = createApplication("other");
		UUID otherDb = createAddon(other, "otherdb");

		assertThat(createServiceStatus(null, "solo", "[{\"addon\":\"" + name("db") + "\"}]"))
				.as("outside an application").isEqualTo(400);
		assertThat(createServiceStatus(app, "nodb", "[{\"addon\":\"missing\"}]")).isEqualTo(404);
		assertThat(createServiceStatus(app, "foreign", "[{\"addon\":\"" + name("otherdb") + "\"}]"))
				.as("another application's add-on").isEqualTo(404);
		assertThat(createServiceStatus(app, "twice", "[{\"addon\":\"" + name("db") + "\"},{\"addon\":\""
				+ name("db") + "\"}]")).isEqualTo(400);
		assertThat(createServiceStatus(app, "reserved", "[{\"addon\":\"" + name("db") + "\",\"env\":\"AWS_DB\"}]"))
				.isEqualTo(400);
		assertThat(db).isNotNull();
		assertThat(otherDb).isNotNull();
	}

	@Test
	void addonNamesAreUniqueWithinAnApplicationOnly() throws Exception {
		UUID shop = createApplication("names-shop");
		UUID blog = createApplication("names-blog");
		createAddon(shop, "db");
		createAddon(blog, "db");

		ResponseEntity<String> again = restTemplate.postForEntity(url("/applications/" + shop + "/addons"),
				json("{\"name\":\"" + name("db") + "\"}"), String.class);
		assertThat(again.getStatusCode().value()).isEqualTo(409);
		assertThat(again.getBody()).contains("ADDON_NAME_EXISTS");
	}

	@Test
	void addonsAreLimitedPerTeam() throws Exception {
		UUID app = createApplication("quota");
		createAddon(app, "one");
		createAddon(app, "two");

		ResponseEntity<String> third = restTemplate.postForEntity(url("/applications/" + app + "/addons"),
				json("{\"name\":\"" + name("three") + "\"}"), String.class);
		assertThat(third.getStatusCode().value()).isEqualTo(409);
		assertThat(third.getBody()).contains("QUOTA_EXCEEDED").contains("$15");

		ResponseEntity<String> unknownType = restTemplate.postForEntity(url("/applications/" + app + "/addons"),
				json("{\"name\":\"" + name("cache") + "\",\"type\":\"redis\"}"), String.class);
		assertThat(unknownType.getStatusCode().value()).isEqualTo(400);
	}

	// --- Helpers ---------------------------------------------------------------------------

	private final String suffix = Long.toString(System.nanoTime(), 36);

	/** Names unique per test, since the database is shared. */
	private String name(String base) {
		return base + "-" + suffix;
	}

	private UUID createApplication(String base) throws Exception {
		ResponseEntity<String> response = restTemplate.postForEntity(url("/applications"),
				json("{\"name\":\"" + name(base) + "\"}"), String.class);
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
		return UUID.fromString(objectMapper.readTree(response.getBody()).get("id").asText());
	}

	private UUID createAddon(UUID app, String base) throws Exception {
		ResponseEntity<String> response = restTemplate.postForEntity(url("/applications/" + app + "/addons"),
				json("{\"name\":\"" + name(base) + "\",\"type\":\"postgres\"}"), String.class);
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(202);
		return UUID.fromString(objectMapper.readTree(response.getBody()).get("id").asText());
	}

	private UUID createService(UUID app, String base, String needs) throws Exception {
		String resolvedNeeds = needs.replace("\"addon\":\"db\"", "\"addon\":\"" + name("db") + "\"");
		ResponseEntity<String> response = restTemplate.postForEntity(url("/services"), json("""
				{"name":"%s","image":"nginx:1.27","cpu":256,"memory":512,"port":8080,"healthCheckPath":"/",
				"replicas":1,"applicationId":"%s","needs":%s}
				""".formatted(name(base), app, resolvedNeeds)), String.class);
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
		return UUID.fromString(objectMapper.readTree(response.getBody()).get("id").asText());
	}

	private int createServiceStatus(UUID app, String base, String needs) {
		String application = app == null ? "null" : "\"" + app + "\"";
		return restTemplate.postForEntity(url("/services"), json("""
				{"name":"%s","image":"nginx:1.27","cpu":256,"memory":512,"port":8080,"healthCheckPath":"/",
				"replicas":1,"applicationId":%s,"needs":%s}
				""".formatted(name(base), application, needs)), String.class).getStatusCode().value();
	}

	/** Looks at the add-on again now, as the add-on loop would once its wait is over. */
	private void reconcileAddon(UUID addonId) {
		expireLease("addons", addonId);
		assertThat(addons.reconcile(addonId)).isTrue();
	}

	private void expireLease(String table, UUID id) {
		jdbcTemplate.update("update " + table + " set locked_until = ? where id = ?",
				Timestamp.from(Instant.now().minusSeconds(1)), id);
	}

	private String addonStatus(UUID addonId) {
		return jdbcTemplate.queryForObject("select status from addons where id = ?", String.class, addonId);
	}

	private String serviceStatus(UUID serviceId) {
		return jdbcTemplate.queryForObject("select status from services where id = ?", String.class, serviceId);
	}

	private String deploymentStatus(UUID serviceId) {
		return jdbcTemplate.queryForObject(
				"select status from deployments where service_id = ? order by created_at desc limit 1",
				String.class, serviceId);
	}

	private UUID revisionId(UUID serviceId, int number) {
		return jdbcTemplate.queryForObject("select id from revisions where service_id = ? and number = ?",
				UUID.class, serviceId, number);
	}

	private List<String> auditActions(UUID applicationId) {
		return jdbcTemplate.queryForList("""
				select action from audit_events
				where application_id = ? or service_id in (select id from services where application_id = ?)
				order by occurred_at
				""", String.class, applicationId, applicationId);
	}

	private JsonNode get(String path) throws Exception {
		ResponseEntity<String> response = restTemplate.getForEntity(url(path), String.class);
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
		return objectMapper.readTree(response.getBody());
	}

	private static String condition(JsonNode conditions, String type) {
		for (JsonNode condition : conditions) {
			if (type.equals(condition.get("type").asText())) {
				String message = condition.get("message").isNull() ? "" : ": " + condition.get("message").asText();
				return condition.get("status").asText() + "/" + condition.get("reason").asText() + message;
			}
		}
		throw new AssertionError("no condition " + type + " in " + conditions);
	}

	private String url(String path) {
		return "http://localhost:" + port + path;
	}

	private static HttpEntity<String> json(String body) {
		HttpHeaders headers = new HttpHeaders();
		headers.set("Content-Type", "application/json");
		return new HttpEntity<>(body, headers);
	}
}
