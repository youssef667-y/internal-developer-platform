package com.example.minipaas;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.minipaas.provider.dashboards.DashboardProvider;
import com.example.minipaas.provider.dashboards.FakeDashboardProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Phase 2, item 3: Cognito authentication, roles, and tenant isolation. Runs with
 * {@code auth.mode=cognito} and tokens signed by {@link TestTokens}.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
		"reconciler.scheduling.enabled=false",
		"auth.mode=cognito",
		"auth.cognito.issuer=" + TestTokens.ISSUER,
		"auth.cognito.client-id=" + TestTokens.CLIENT_ID})
@Import({TestcontainersConfiguration.class, TestTokens.DecoderConfiguration.class})
class AuthAndTenancyTests {

	@LocalServerPort
	private int port;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private DashboardProvider dashboardProvider;

	private final TestRestTemplate restTemplate = new TestRestTemplate();

	// --- Authentication ----------------------------------------------------------------------

	@Test
	void requestsWithoutAValidAccessTokenAreRejected() {
		ResponseEntity<String> none = call(HttpMethod.GET, "/services", null, null);
		assertThat(none.getStatusCode().value()).isEqualTo(401);
		assertThat(none.getBody()).contains("\"code\":\"UNAUTHENTICATED\"");
		assertThat(none.getHeaders().getFirst("WWW-Authenticate")).startsWith("Bearer");

		String[] groups = {"tenant-alpha", "developer"};
		for (String token : List.of(
				"not-a-jwt",
				TestTokens.signedWithAnotherKey("mallory", groups),
				TestTokens.expired("alice", groups),
				TestTokens.withClaim("alice", "token_use", "id", groups),
				TestTokens.withClaim("alice", "client_id", "some-other-client", groups),
				TestTokens.withClaim("alice", "iss", "https://cognito-idp.eu-north-1.amazonaws.com/other", groups))) {
			ResponseEntity<String> response = call(HttpMethod.GET, "/services", token, null);
			assertThat(response.getStatusCode().value()).as(token).isEqualTo(401);
			assertThat(response.getBody()).contains("UNAUTHENTICATED");
		}
	}

	@Test
	void documentationAndHealthNeedNoToken() {
		assertThat(call(HttpMethod.GET, "/actuator/health", null, null).getStatusCode().value()).isEqualTo(200);
		assertThat(call(HttpMethod.GET, "/v3/api-docs", null, null).getStatusCode().value()).isEqualTo(200);
	}

	@Test
	void meDescribesTheSignedInUserAndRegistersTheirTenant() throws Exception {
		String tenant = "team" + System.nanoTime();
		String token = TestTokens.accessToken("alice", "tenant-" + tenant, "viewer", "developer");

		JsonNode me = json(call(HttpMethod.GET, "/me", token, null));

		assertThat(me.get("username").asText()).isEqualTo("alice");
		assertThat(me.get("tenantName").asText()).isEqualTo(tenant);
		assertThat(me.get("role").asText()).as("the highest role wins").isEqualTo("DEVELOPER");
		assertThat(me.get("canAct").asBoolean()).isTrue();
		assertThat(me.get("authMode").asText()).isEqualTo("cognito");
		assertThat(jdbcTemplate.queryForObject("select id from tenants where name = ?", UUID.class, tenant))
				.isEqualTo(UUID.fromString(me.get("tenantId").asText()));
	}

	@Test
	void usersWithoutExactlyOneTenantAndARoleMayDoNothing() throws Exception {
		List<String> tokens = List.of(
				TestTokens.accessToken("no-groups"),
				TestTokens.accessToken("no-role", "tenant-alpha"),
				TestTokens.accessToken("no-tenant", "admin"),
				TestTokens.accessToken("two-tenants", "tenant-alpha", "tenant-beta", "admin"),
				TestTokens.accessToken("bad-tenant-name", "tenant-Not_Valid", "admin"));

		for (String token : tokens) {
			assertThat(json(call(HttpMethod.GET, "/me", token, null)).get("canAct").asBoolean()).isFalse();
			ResponseEntity<String> list = call(HttpMethod.GET, "/services", token, null);
			assertThat(list.getStatusCode().value()).isEqualTo(403);
			assertThat(list.getBody()).contains("\"code\":\"FORBIDDEN\"");
		}
	}

	// --- Roles -------------------------------------------------------------------------------

	@Test
	void rolesLimitWhatAMemberMayDo() throws Exception {
		String tenant = "roles" + System.nanoTime();
		String viewer = TestTokens.accessToken("vera", "tenant-" + tenant, "viewer");
		String developer = TestTokens.accessToken("dev", "tenant-" + tenant, "developer");
		String admin = TestTokens.accessToken("ada", "tenant-" + tenant, "admin");

		assertThat(call(HttpMethod.POST, "/services", viewer, serviceBody("by-viewer")).getStatusCode().value())
				.isEqualTo(403);
		ResponseEntity<String> created = call(HttpMethod.POST, "/services", developer, serviceBody("roles-app"));
		assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(201);
		String id = json(created).get("id").asText();

		assertThat(call(HttpMethod.GET, "/services/" + id, viewer, null).getStatusCode().value()).isEqualTo(200);
		assertThat(call(HttpMethod.GET, "/services/" + id + "/secrets", viewer, null).getStatusCode().value())
				.isEqualTo(200);
		assertThat(call(HttpMethod.POST, "/services/" + id + "/deploy", viewer, "{\"image\":\"nginx:1.28\"}")
				.getStatusCode().value()).isEqualTo(403);
		assertThat(call(HttpMethod.PUT, "/services/" + id + "/secrets/TOKEN", viewer, "{\"value\":\"x\"}")
				.getStatusCode().value()).isEqualTo(403);

		assertThat(call(HttpMethod.POST, "/services/" + id + "/deploy", developer, "{\"image\":\"nginx:1.28\"}")
				.getStatusCode().value()).isEqualTo(202);
		assertThat(call(HttpMethod.PUT, "/services/" + id + "/env", developer, "{\"env\":{\"A\":\"1\"}}")
				.getStatusCode().value()).isEqualTo(202);
		assertThat(call(HttpMethod.DELETE, "/services/" + id, developer, null).getStatusCode().value())
				.as("only admins delete services").isEqualTo(403);

		assertThat(call(HttpMethod.DELETE, "/services/" + id, admin, null).getStatusCode().value()).isEqualTo(202);
	}

	@Test
	void unlistedEndpointsAreClosed() {
		String admin = TestTokens.accessToken("ada", "tenant-alpha", "admin");

		assertThat(call(HttpMethod.PATCH, "/services", admin, "{}").getStatusCode().value()).isEqualTo(403);
		assertThat(call(HttpMethod.POST, "/actuator/shutdown", admin, null).getStatusCode().value()).isEqualTo(403);
	}

	// --- Tenant isolation ------------------------------------------------------------------

	@Test
	void tenantsCannotSeeOrChangeEachOthersServices() throws Exception {
		long suffix = System.nanoTime();
		String alpha = TestTokens.accessToken("alice", "tenant-alpha" + suffix, "admin");
		String beta = TestTokens.accessToken("bob", "tenant-beta" + suffix, "admin");
		String name = "isolated-" + suffix;
		ResponseEntity<String> created = call(HttpMethod.POST, "/services", alpha, serviceBody(name));
		assertThat(created.getStatusCode().value()).isEqualTo(201);
		String id = json(created).get("id").asText();
		String revisionId = json(created).get("desiredRevisionId").asText();
		assertThat(call(HttpMethod.PUT, "/services/" + id + "/secrets/TOKEN", alpha, "{\"value\":\"alpha-only\"}")
				.getStatusCode().value()).isEqualTo(202);
		long generation = generation(id);

		List<ResponseEntity<String>> attempts = new ArrayList<>();
		attempts.add(call(HttpMethod.GET, "/services/" + id, beta, null));
		attempts.add(call(HttpMethod.GET, "/services/" + id + "/revisions", beta, null));
		attempts.add(call(HttpMethod.GET, "/services/" + id + "/revisions/" + revisionId, beta, null));
		attempts.add(call(HttpMethod.GET, "/services/" + id + "/deployments", beta, null));
		attempts.add(call(HttpMethod.GET, "/services/" + id + "/env", beta, null));
		attempts.add(call(HttpMethod.GET, "/services/" + id + "/secrets", beta, null));
		attempts.add(call(HttpMethod.GET, "/services/" + id + "/logs", beta, null));
		attempts.add(call(HttpMethod.GET, "/services/" + id + "/audit", beta, null));
		attempts.add(call(HttpMethod.POST, "/services/" + id + "/deploy", beta, "{\"image\":\"evil:latest\"}"));
		attempts.add(call(HttpMethod.POST, "/services/" + id + "/rollback", beta, null));
		attempts.add(call(HttpMethod.PUT, "/services/" + id + "/env", beta, "{\"env\":{\"EVIL\":\"1\"}}"));
		attempts.add(call(HttpMethod.PUT, "/services/" + id + "/secrets/TOKEN", beta, "{\"value\":\"stolen\"}"));
		attempts.add(call(HttpMethod.DELETE, "/services/" + id + "/secrets/TOKEN", beta, null));
		attempts.add(call(HttpMethod.DELETE, "/services/" + id, beta, null));

		for (ResponseEntity<String> attempt : attempts) {
			assertThat(attempt.getStatusCode().value()).as(attempt.getBody()).isEqualTo(404);
			assertThat(attempt.getBody()).contains("SERVICE_NOT_FOUND").doesNotContain(name);
		}
		assertThat(json(call(HttpMethod.GET, "/services", beta, null)).get("content").toString()).doesNotContain(id);
		assertThat(json(call(HttpMethod.GET, "/audit", beta, null)).get("content").toString()).doesNotContain(id);
		assertThat(generation(id)).as("nothing changed").isEqualTo(generation);
		assertThat(jdbcTemplate.queryForObject("select status from services where id = ?", String.class,
				UUID.fromString(id))).isEqualTo("DEPLOYING");

		// Names are unique per tenant only.
		assertThat(call(HttpMethod.POST, "/services", beta, serviceBody(name)).getStatusCode().value())
				.isEqualTo(201);
		assertThat(json(call(HttpMethod.GET, "/services", alpha, null)).get("content").toString()).contains(id);
	}

	// --- Grafana access ----------------------------------------------------------------------

	@Test
	void staticSitesBelongToOneTeamAndDeletingThemIsForAdmins() throws Exception {
		String tenant = "sites" + System.nanoTime();
		String viewer = TestTokens.accessToken("vera", "tenant-" + tenant, "viewer");
		String developer = TestTokens.accessToken("dev", "tenant-" + tenant, "developer");
		String admin = TestTokens.accessToken("ada", "tenant-" + tenant, "admin");
		String outsider = TestTokens.accessToken("eve", "tenant-other" + System.nanoTime(), "admin");
		String app = json(call(HttpMethod.POST, "/applications", developer, "{\"name\":\"shop\"}")).get("id").asText();

		assertThat(upload("/applications/" + app + "/sites", viewer).getStatusCode().value()).isEqualTo(403);
		assertThat(upload("/applications/" + app + "/sites", outsider).getStatusCode().value())
				.as("another team's application does not exist for them").isEqualTo(404);
		ResponseEntity<String> created = upload("/applications/" + app + "/sites", developer);
		assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(202);
		String site = objectMapper.readTree(created.getBody()).get("id").asText();
		assertThat(jdbcTemplate.queryForObject("select tenant_id from sites where id = ?::uuid", UUID.class, site))
				.isEqualTo(jdbcTemplate.queryForObject("select id from tenants where name = ?", UUID.class, tenant));

		assertThat(call(HttpMethod.GET, "/sites/" + site, viewer, null).getStatusCode().value()).isEqualTo(200);
		for (ResponseEntity<String> response : List.of(
				call(HttpMethod.GET, "/sites/" + site, outsider, null),
				upload("/sites/" + site + "/revisions", outsider),
				call(HttpMethod.POST, "/sites/" + site + "/rollback", outsider, "{\"revision\":1}"),
				call(HttpMethod.DELETE, "/sites/" + site + "?confirm=www", outsider, null))) {
			assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(404);
		}
		assertThat(upload("/sites/" + site + "/revisions", viewer).getStatusCode().value()).isEqualTo(403);
		assertThat(upload("/sites/" + site + "/revisions", developer).getStatusCode().value()).isEqualTo(202);
		assertThat(call(HttpMethod.DELETE, "/sites/" + site + "?confirm=www", developer, null).getStatusCode().value())
				.isEqualTo(403);
		assertThat(call(HttpMethod.DELETE, "/sites/" + site + "?confirm=www", admin, null).getStatusCode().value())
				.isEqualTo(202);
		jdbcTemplate.update("update sites set status = 'DELETED' where id = ?::uuid", site);
	}

	@Test
	void membersGetGrafanaAccessToTheirOwnTeamOnly() throws Exception {
		FakeDashboardProvider fake = (FakeDashboardProvider) dashboardProvider;
		String tenant = "graf" + System.nanoTime();
		String login = "grafana-user-" + System.nanoTime();
		String token = TestTokens.accessToken(login, "tenant-" + tenant, "viewer");

		ResponseEntity<String> beforeSignIn = call(HttpMethod.POST, "/me/dashboards-access", token, null);
		assertThat(beforeSignIn.getStatusCode().value()).isEqualTo(409);
		assertThat(beforeSignIn.getBody()).contains("GRAFANA_USER_NOT_FOUND");

		fake.addGrafanaUser(login);
		ResponseEntity<String> granted = call(HttpMethod.POST, "/me/dashboards-access", token, null);
		assertThat(granted.getStatusCode().value()).isEqualTo(200);
		assertThat(fake.team(login)).contains("tenant-" + tenant);

		String outsider = TestTokens.accessToken("nobody", "tenant-" + tenant);
		assertThat(call(HttpMethod.POST, "/me/dashboards-access", outsider, null).getStatusCode().value())
				.as("no role, no access").isEqualTo(403);
	}

	// --- Helpers -----------------------------------------------------------------------------

	private ResponseEntity<String> call(HttpMethod method, String path, String token, String body) {
		HttpHeaders headers = new HttpHeaders();
		if (token != null) {
			headers.setBearerAuth(token);
		}
		if (body != null) {
			headers.set("Content-Type", "application/json");
		}
		return restTemplate.exchange("http://localhost:" + port + path, method, new HttpEntity<>(body, headers),
				String.class);
	}

	private ResponseEntity<String> upload(String path, String token) {
		java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
		try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
			zip.putNextEntry(new java.util.zip.ZipEntry("index.html"));
			zip.write("<html></html>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
			zip.closeEntry();
		} catch (java.io.IOException impossible) {
			throw new IllegalStateException(impossible);
		}
		org.springframework.util.LinkedMultiValueMap<String, Object> body = new org.springframework.util.LinkedMultiValueMap<>();
		body.add("name", "www");
		body.add("archive", new org.springframework.core.io.ByteArrayResource(bytes.toByteArray()) {
			@Override
			public String getFilename() {
				return "build.zip";
			}
		});
		HttpHeaders headers = new HttpHeaders();
		headers.setBearerAuth(token);
		headers.setContentType(org.springframework.http.MediaType.MULTIPART_FORM_DATA);
		return restTemplate.exchange("http://localhost:" + port + path, HttpMethod.POST, new HttpEntity<>(body, headers),
				String.class);
	}

	private JsonNode json(ResponseEntity<String> response) throws Exception {
		assertThat(response.getStatusCode().is2xxSuccessful()).as(response.getBody()).isTrue();
		return objectMapper.readTree(response.getBody());
	}

	private long generation(String id) {
		return jdbcTemplate.queryForObject("select generation from services where id = ?", Long.class,
				UUID.fromString(id));
	}

	private static String serviceBody(String name) {
		return """
				{"name":"%s","image":"nginx:1.27","cpu":256,"memory":512,
				"port":8080,"healthCheckPath":"/","replicas":1}
				""".formatted(name);
	}
}
