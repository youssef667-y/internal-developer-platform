package com.example.minipaas;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.minipaas.provider.site.FakeSiteProvider;
import com.example.minipaas.provider.site.SiteFile;
import com.example.minipaas.provider.site.SiteProvider;
import com.example.minipaas.reconciler.AddonReconcilerEngine;
import com.example.minipaas.reconciler.ReconcilerEngine;
import com.example.minipaas.reconciler.SiteReconcilerEngine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

/**
 * Phase 3, item 3: static sites (ADR 0024) against the fake site provider and a real Postgres:
 * upload, deploy through the reconciler, a new build, rollback, the API wiring, quotas, refused
 * archives and deletion.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "reconciler.scheduling.enabled=false")
@Import(TestcontainersConfiguration.class)
class StaticSitesTests {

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
	private SiteReconcilerEngine sites;

	@Autowired
	private SiteProvider siteProvider;

	private final TestRestTemplate restTemplate = new TestRestTemplate();
	private FakeSiteProvider fake;

	@BeforeEach
	void setUp() {
		fake = (FakeSiteProvider) siteProvider;
		fake.setDeployObservations(0);
		fake.setFailing(null);
	}

	/** The quota counts live sites of the team; each test starts without any. */
	@AfterEach
	void forgetSites() {
		jdbcTemplate.update("update sites set status = 'DELETED' where status <> 'DELETED'");
		fake.setDeployObservations(0);
		fake.setFailing(null);
	}

	@Test
	void aSiteIsUploadedServedThroughItsDistributionAndSendsApiCallsToItsService() throws Exception {
		fake.setDeployObservations(1);
		UUID app = createApplication("web");
		UUID api = createService(app, "api");
		services.reconcile(api);
		String serviceHost = URI.create(get("/services/" + api).get("url").asText()).getHost();

		ResponseEntity<String> created = upload("/applications/" + app + "/sites",
				Map.of("name", name("www"), "api", name("api")), build("v1"));

		assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(202);
		JsonNode site = objectMapper.readTree(created.getBody());
		UUID siteId = UUID.fromString(site.get("id").asText());
		assertThat(created.getHeaders().getLocation()).hasPath("/sites/" + siteId);
		assertThat(site.get("status").asText()).isEqualTo("CREATING");
		assertThat(site.get("ready").asBoolean()).isFalse();
		assertThat(site.get("api").asText()).isEqualTo(name("api"));
		assertThat(site.get("desiredRevision").asInt()).isEqualTo(1);
		assertThat(site.get("liveRevision").isNull()).isTrue();
		assertThat(site.get("revisions").get(0).get("files").asInt()).isEqualTo(2);
		UUID revision1 = revisionId(siteId, 1);
		assertThat(fake.build(siteId, revision1)).hasValueSatisfying(files -> assertThat(files)
				.extracting(SiteFile::path).containsExactlyInAnyOrder("index.html", "assets/app-1.js"));

		reconcileSite(siteId);
		site = get("/sites/" + siteId);
		assertThat(site.get("status").asText()).as("the distribution is still deploying").isEqualTo("CREATING");
		assertThat(site.get("url").asText()).startsWith("https://d").endsWith(".cloudfront.fake");
		reconcileSite(siteId);

		site = get("/sites/" + siteId);
		assertThat(site.get("status").asText()).isEqualTo("LIVE");
		assertThat(site.get("ready").asBoolean()).isTrue();
		assertThat(site.get("liveRevision").asInt()).isEqualTo(1);
		assertThat(fake.servedRevision(siteId)).contains(revision1);
		assertThat(fake.apiHost(siteId)).as("/api/* reaches the service by its host").contains(serviceHost);
		assertThat(site.toString()).doesNotContain("arn:").doesNotContain("FAKE");

		JsonNode component = component(get("/applications/" + app), "site");
		assertThat(component.get("name").asText()).isEqualTo(name("www"));
		assertThat(component.get("type").asText()).isEqualTo("static-site");
		assertThat(component.get("ready").asBoolean()).isTrue();
		assertThat(component.get("api").asText()).isEqualTo(name("api"));
		assertThat(component.get("url").asText()).isEqualTo(site.get("url").asText());
		assertThat(auditActions(siteId)).containsExactly("site.create", "site.live");
	}

	@Test
	void aNewBuildIsServedOnceDeployedAndAnEarlierOneCanBeServedAgain() throws Exception {
		UUID app = createApplication("roll");
		UUID siteId = createSite(app, "www", null);
		reconcileSite(siteId);
		assertThat(get("/sites/" + siteId).get("status").asText()).isEqualTo("LIVE");
		assertThat(fake.apiHost(siteId)).as("no API").isEmpty();

		fake.setDeployObservations(1);
		ResponseEntity<String> deployed = upload("/sites/" + siteId + "/revisions", Map.of(), build("v2"));
		assertThat(deployed.getStatusCode().value()).as(deployed.getBody()).isEqualTo(202);
		JsonNode site = objectMapper.readTree(deployed.getBody());
		assertThat(site.get("status").asText()).isEqualTo("DEPLOYING");
		assertThat(site.get("desiredRevision").asInt()).isEqualTo(2);
		assertThat(site.get("liveRevision").asInt()).as("the old build is served meanwhile").isEqualTo(1);
		assertThat(site.get("revisions")).extracting(revision -> revision.get("number").asInt()).containsExactly(2, 1);

		reconcileSite(siteId);
		assertThat(get("/sites/" + siteId).get("liveRevision").asInt()).isEqualTo(1);
		reconcileSite(siteId);
		site = get("/sites/" + siteId);
		assertThat(site.get("status").asText()).isEqualTo("LIVE");
		assertThat(site.get("liveRevision").asInt()).isEqualTo(2);
		assertThat(fake.servedRevision(siteId)).contains(revisionId(siteId, 2));

		fake.setDeployObservations(0);
		ResponseEntity<String> rollback = restTemplate.postForEntity(url("/sites/" + siteId + "/rollback"),
				json("{\"revision\":1}"), String.class);
		assertThat(rollback.getStatusCode().value()).as(rollback.getBody()).isEqualTo(202);
		reconcileSite(siteId);
		site = get("/sites/" + siteId);
		assertThat(site.get("liveRevision").asInt()).isEqualTo(1);
		assertThat(site.get("revisions")).extracting(revision -> revision.get("number").asInt())
				.as("a rollback stores nothing new").containsExactly(2, 1);
		assertThat(fake.servedRevision(siteId)).contains(revisionId(siteId, 1));

		assertThat(restTemplate.postForEntity(url("/sites/" + siteId + "/rollback"), json("{\"revision\":1}"), String.class)
				.getBody()).contains("ROLLBACK_NOT_POSSIBLE");
		assertThat(restTemplate.postForEntity(url("/sites/" + siteId + "/rollback"), json("{\"revision\":9}"), String.class)
				.getStatusCode().value()).isEqualTo(404);
		assertThat(auditActions(siteId)).containsExactly(
				"site.create", "site.live", "site.deploy", "site.live", "site.rollback", "site.live");
	}

	@Test
	void unusableUploadsAreRefusedBeforeAnythingIsStored() throws Exception {
		UUID app = createApplication("bad");

		Map<String, String> noIndex = Map.of("app.js", "x");
		ResponseEntity<String> missing = upload("/applications/" + app + "/sites", Map.of("name", name("www")), zip(noIndex));
		assertThat(missing.getStatusCode().value()).isEqualTo(400);
		assertThat(missing.getBody()).contains("INVALID_ARCHIVE").contains("no index.html");

		ResponseEntity<String> escape = upload("/applications/" + app + "/sites", Map.of("name", name("www")),
				zip(Map.of("index.html", "x", "../../etc/cron.d/job", "y")));
		assertThat(escape.getStatusCode().value()).isEqualTo(400);
		assertThat(escape.getBody()).contains("unsafe path");

		ResponseEntity<String> notZip = upload("/applications/" + app + "/sites", Map.of("name", name("www")),
				"<html></html>".getBytes(StandardCharsets.UTF_8));
		assertThat(notZip.getStatusCode().value()).isEqualTo(400);

		ResponseEntity<String> badName = upload("/applications/" + app + "/sites", Map.of("name", "Not_Valid"), build("v1"));
		assertThat(badName.getStatusCode().value()).isEqualTo(400);

		ResponseEntity<String> noApi = upload("/applications/" + app + "/sites",
				Map.of("name", name("www"), "api", "missing"), build("v1"));
		assertThat(noApi.getStatusCode().value()).isEqualTo(400);
		assertThat(noApi.getBody()).contains("API_SERVICE_NOT_FOUND");

		ResponseEntity<String> noArchive = upload("/applications/" + app + "/sites", Map.of("name", name("www")), null);
		assertThat(noArchive.getStatusCode().value()).isEqualTo(400);

		assertThat(jdbcTemplate.queryForObject("select count(*) from sites where application_id = ?", Integer.class, app))
				.isZero();
	}

	@Test
	void aTeamHasAFewSitesAtMostAndNamesAreUniquePerApplication() throws Exception {
		UUID app = createApplication("quota");
		createSite(app, "one", null);
		assertThat(upload("/applications/" + app + "/sites", Map.of("name", name("one")), build("v1")).getBody())
				.contains("SITE_NAME_EXISTS");
		createSite(app, "two", null);
		createSite(app, "three", null);

		ResponseEntity<String> fourth = upload("/applications/" + app + "/sites", Map.of("name", name("four")), build("v1"));

		assertThat(fourth.getStatusCode().value()).isEqualTo(409);
		assertThat(fourth.getBody()).contains("QUOTA_EXCEEDED");
	}

	@Test
	void aSiteFailingToDeployIsDegradedAndKeepsServingItsLiveBuild() throws Exception {
		UUID app = createApplication("fail");
		UUID siteId = createSite(app, "www", null);
		reconcileSite(siteId);
		upload("/sites/" + siteId + "/revisions", Map.of(), build("v2"));

		fake.setFailing(com.example.minipaas.provider.ProviderOperation.ENSURE_SITE);
		reconcileSite(siteId);

		JsonNode site = get("/sites/" + siteId);
		assertThat(site.get("status").asText()).isEqualTo("DEGRADED");
		assertThat(site.get("liveRevision").asInt()).isEqualTo(1);
		assertThat(site.get("message").asText()).contains("ENSURE_SITE");

		fake.setFailing(null);
		reconcileSite(siteId);
		assertThat(get("/sites/" + siteId).get("status").asText()).isEqualTo("LIVE");
		assertThat(get("/sites/" + siteId).get("liveRevision").asInt()).isEqualTo(2);
	}

	@Test
	void deletingNeedsTheNameAndRemovesTheDistributionThenEveryBuild() throws Exception {
		UUID app = createApplication("del");
		UUID api = createService(app, "api");
		services.reconcile(api);
		UUID siteId = createSite(app, "www", name("api"));
		reconcileSite(siteId);

		ResponseEntity<String> serviceDelete = restTemplate.exchange(url("/services/" + api), HttpMethod.DELETE, null, String.class);
		assertThat(serviceDelete.getStatusCode().value()).as("a site still sends /api/* there").isEqualTo(409);
		assertThat(serviceDelete.getBody()).contains("SERVICE_IN_USE").contains(name("www"));

		assertThat(restTemplate.exchange(url("/sites/" + siteId), HttpMethod.DELETE, null, String.class)
				.getBody()).contains("CONFIRMATION_REQUIRED");
		ResponseEntity<String> deleted = restTemplate.exchange(url("/sites/" + siteId + "?confirm=" + name("www")),
				HttpMethod.DELETE, null, String.class);
		assertThat(deleted.getStatusCode().value()).isEqualTo(202);
		assertThat(objectMapper.readTree(deleted.getBody()).get("status").asText()).isEqualTo("DELETING");
		assertThat(upload("/sites/" + siteId + "/revisions", Map.of(), build("v2")).getBody()).contains("SITE_DELETING");

		reconcileSite(siteId);

		assertThat(get("/sites/" + siteId).get("status").asText()).isEqualTo("DELETED");
		assertThat(fake.wasDeleted(siteId)).isTrue();
		assertThat(fake.build(siteId, revisionId(siteId, 1))).isEmpty();
		assertThat(restTemplate.exchange(url("/services/" + api), HttpMethod.DELETE, null, String.class)
				.getStatusCode().value()).as("nothing uses the service any more").isEqualTo(202);
		assertThat(auditActions(siteId)).containsExactly("site.create", "site.live", "site.delete", "site.deleted");
	}

	@Test
	void deletingTheApplicationDeletesItsSitesToo() throws Exception {
		UUID app = createApplication("whole");
		UUID api = createService(app, "api");
		services.reconcile(api);
		UUID siteId = createSite(app, "www", name("api"));
		reconcileSite(siteId);

		ResponseEntity<String> deleted = restTemplate.exchange(url("/applications/" + app + "?confirm=" + name("whole")),
				HttpMethod.DELETE, null, String.class);
		assertThat(deleted.getStatusCode().value()).as(deleted.getBody()).isEqualTo(202);
		assertThat(jdbcTemplate.queryForObject("select status from sites where id = ?", String.class, siteId))
				.isEqualTo("DELETING");

		addons.finishDeletedApplications();
		assertThat(applicationStatus(app)).as("its site is still being deleted").isEqualTo("DELETING");

		reconcileSite(siteId);
		expireLease("services", api);
		services.reconcile(api);
		addons.finishDeletedApplications();

		assertThat(fake.wasDeleted(siteId)).isTrue();
		assertThat(applicationStatus(app)).isEqualTo("DELETED");
	}

	// --- Helpers ---------------------------------------------------------------------------

	private final String suffix = Long.toString(System.nanoTime(), 36);

	private String name(String base) {
		return base + "-" + suffix;
	}

	private UUID createApplication(String base) throws Exception {
		ResponseEntity<String> response = restTemplate.postForEntity(url("/applications"),
				json("{\"name\":\"" + name(base) + "\"}"), String.class);
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
		return UUID.fromString(objectMapper.readTree(response.getBody()).get("id").asText());
	}

	private UUID createService(UUID app, String base) throws Exception {
		ResponseEntity<String> response = restTemplate.postForEntity(url("/services"), json("""
				{"name":"%s","image":"nginx:1.27","cpu":256,"memory":512,"port":8080,"healthCheckPath":"/",
				"replicas":1,"applicationId":"%s"}
				""".formatted(name(base), app)), String.class);
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
		return UUID.fromString(objectMapper.readTree(response.getBody()).get("id").asText());
	}

	private UUID createSite(UUID app, String base, String api) throws Exception {
		Map<String, String> fields = new LinkedHashMap<>();
		fields.put("name", name(base));
		if (api != null) {
			fields.put("api", api);
		}
		ResponseEntity<String> response = upload("/applications/" + app + "/sites", fields, build("v1"));
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(202);
		return UUID.fromString(objectMapper.readTree(response.getBody()).get("id").asText());
	}

	private ResponseEntity<String> upload(String path, Map<String, String> fields, byte[] archive) {
		MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
		fields.forEach(body::add);
		if (archive != null) {
			body.add("archive", new ByteArrayResource(archive) {
				@Override
				public String getFilename() {
					return "build.zip";
				}
			});
		}
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.MULTIPART_FORM_DATA);
		return restTemplate.postForEntity(url(path), new HttpEntity<>(body, headers), String.class);
	}

	/** A small Vite-like build: an index page and one hashed asset. */
	private static byte[] build(String version) {
		Map<String, String> files = new LinkedHashMap<>();
		files.put("dist/index.html", "<html><body>" + version + "</body></html>");
		files.put("dist/assets/app-1.js", "console.log('" + version + "')");
		return zip(files);
	}

	private static byte[] zip(Map<String, String> entries) {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			for (Map.Entry<String, String> entry : entries.entrySet()) {
				zip.putNextEntry(new ZipEntry(entry.getKey()));
				zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
				zip.closeEntry();
			}
		} catch (IOException impossible) {
			throw new IllegalStateException(impossible);
		}
		return bytes.toByteArray();
	}

	/** Looks at the site again now, as the site loop would once its wait is over. */
	private void reconcileSite(UUID siteId) {
		expireLease("sites", siteId);
		assertThat(sites.reconcile(siteId)).isTrue();
	}

	private void expireLease(String table, UUID id) {
		jdbcTemplate.update("update " + table + " set locked_until = ? where id = ?",
				Timestamp.from(Instant.now().minusSeconds(1)), id);
	}

	private UUID revisionId(UUID siteId, int number) {
		return jdbcTemplate.queryForObject("select id from site_revisions where site_id = ? and number = ?",
				UUID.class, siteId, number);
	}

	private String applicationStatus(UUID applicationId) {
		return jdbcTemplate.queryForObject("select status from applications where id = ?", String.class, applicationId);
	}

	private List<String> auditActions(UUID siteId) {
		return jdbcTemplate.queryForList("select action from audit_events where site_id = ? order by occurred_at, id",
				String.class, siteId);
	}

	private static JsonNode component(JsonNode application, String kind) {
		for (JsonNode component : application.get("components")) {
			if (kind.equals(component.get("kind").asText())) {
				return component;
			}
		}
		throw new AssertionError("no " + kind + " in " + application);
	}

	private JsonNode get(String path) throws Exception {
		ResponseEntity<String> response = restTemplate.getForEntity(url(path), String.class);
		assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
		return objectMapper.readTree(response.getBody());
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
