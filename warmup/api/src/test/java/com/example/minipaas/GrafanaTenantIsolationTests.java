package com.example.minipaas;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.minipaas.provider.dashboards.DashboardProvider;
import com.example.minipaas.provider.dashboards.DashboardProvider.DashboardSpec;
import com.example.minipaas.provider.dashboards.GrafanaDashboardProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Phase 2: a user from tenant A cannot read tenant B's dashboards. Runs the real Grafana in a
 * container and drives it through {@link GrafanaDashboardProvider}, as the control plane does.
 */
@Testcontainers
class GrafanaTenantIsolationTests {

	static final String GRAFANA_IMAGE = "grafana/grafana:" + GrafanaVersion.VERSION;
	private static final String ADMIN_PASSWORD = "admin-test-password";
	private static final String USER_PASSWORD = "user-test-password";

	@Container
	static final GenericContainer<?> grafana = new GenericContainer<>(GRAFANA_IMAGE)
			.withEnv("GF_SECURITY_ADMIN_PASSWORD", ADMIN_PASSWORD)
			.withEnv("GF_USERS_AUTO_ASSIGN_ORG_ROLE", "Viewer")
			.withEnv("GF_ANALYTICS_REPORTING_ENABLED", "false")
			.withEnv("GF_ANALYTICS_CHECK_FOR_UPDATES", "false")
			.withExposedPorts(3000)
			.waitingFor(Wait.forHttp("/api/health").forStatusCode(200))
			.withStartupTimeout(Duration.ofMinutes(3));

	private static final HttpClient http = HttpClient.newHttpClient();
	private static final ObjectMapper json = new ObjectMapper();
	private static DashboardProvider dashboards;

	private final UUID alphaTenant = UUID.randomUUID();
	private final UUID betaTenant = UUID.randomUUID();
	private final UUID alphaService = UUID.randomUUID();
	private final UUID betaService = UUID.randomUUID();

	@BeforeAll
	static void createServiceAccount() throws Exception {
		JsonNode account = call("POST", "/api/serviceaccounts", "admin", ADMIN_PASSWORD,
				"{\"name\":\"control-plane\",\"role\":\"Admin\"}");
		JsonNode token = call("POST", "/api/serviceaccounts/" + account.get("id").asLong() + "/tokens", "admin",
				ADMIN_PASSWORD, "{\"name\":\"test\"}");
		String template = new ClassPathResource("grafana/service-dashboard.json").getContentAsString(StandardCharsets.UTF_8);
		dashboards = GrafanaDashboardProvider.withToken(url(""), token.get("key").asText(), template);
	}

	@Test
	void eachTenantSeesOnlyItsOwnDashboards() throws Exception {
		String alpha = "alpha" + suffix();
		String beta = "beta" + suffix();
		// The same service name in two tenants: the uids differ, the folders keep them apart.
		dashboards.ensureServiceDashboard(new DashboardSpec(alphaTenant, alpha, alphaService, "api"));
		dashboards.ensureServiceDashboard(new DashboardSpec(betaTenant, beta, betaService, "api"));
		String alice = createUser("alice" + suffix());
		String bob = createUser("bob" + suffix());
		String carol = createUser("carol" + suffix());
		assertThat(dashboards.grantTenantAccess(alpha, alice)).isTrue();
		assertThat(dashboards.grantTenantAccess(beta, bob)).isTrue();

		assertThat(status("GET", "/api/dashboards/uid/" + DashboardProvider.dashboardUid(alphaService), alice))
				.isEqualTo(200);
		assertThat(status("GET", "/api/dashboards/uid/" + DashboardProvider.dashboardUid(betaService), alice))
				.as("alice reads beta's dashboard").isIn(403, 404);
		assertThat(status("GET", "/api/folders/" + DashboardProvider.folderUid(betaTenant), alice))
				.as("alice reads beta's folder").isIn(403, 404);
		assertThat(status("GET", "/api/dashboards/uid/" + DashboardProvider.dashboardUid(betaService), bob))
				.isEqualTo(200);
		assertThat(status("GET", "/api/dashboards/uid/" + DashboardProvider.dashboardUid(alphaService), bob))
				.as("bob reads alpha's dashboard").isIn(403, 404);

		assertThat(searchAs(alice)).contains(DashboardProvider.dashboardUid(alphaService))
				.doesNotContain(DashboardProvider.dashboardUid(betaService));
		assertThat(searchAs(bob)).contains(DashboardProvider.dashboardUid(betaService))
				.doesNotContain(DashboardProvider.dashboardUid(alphaService));
		assertThat(searchAs(carol)).as("a signed-in user in no team").isEmpty();

		// Tenants cannot change their dashboards (they are regenerated on every deploy).
		JsonNode own = call("GET", "/api/dashboards/uid/" + DashboardProvider.dashboardUid(alphaService), alice,
				USER_PASSWORD, null);
		assertThat(own.path("meta").path("canEdit").asBoolean()).isFalse();
		assertThat(own.path("meta").path("canSave").asBoolean()).isFalse();
	}

	@Test
	void movingAUserToAnotherTeamTakesAwayTheOldFolder() throws Exception {
		String alpha = "alpha" + suffix();
		String beta = "beta" + suffix();
		dashboards.ensureServiceDashboard(new DashboardSpec(alphaTenant, alpha, alphaService, "web"));
		dashboards.ensureServiceDashboard(new DashboardSpec(betaTenant, beta, betaService, "web"));
		String dave = createUser("dave" + suffix());

		dashboards.grantTenantAccess(alpha, dave);
		dashboards.grantTenantAccess(beta, dave);

		assertThat(searchAs(dave)).containsExactly(DashboardProvider.dashboardUid(betaService));
		assertThat(dashboards.grantTenantAccess(beta, "never-signed-in-" + suffix())).isFalse();
	}

	@Test
	void dashboardsAreFilteredByTheServiceAndUpdatedAndDeletedInPlace() throws Exception {
		String alpha = "alpha" + suffix();
		DashboardSpec spec = new DashboardSpec(alphaTenant, alpha, alphaService, "checkout");
		dashboards.ensureServiceDashboard(spec);
		dashboards.ensureServiceDashboard(spec);

		JsonNode dashboard = call("GET", "/api/dashboards/uid/" + DashboardProvider.dashboardUid(alphaService),
				"admin", ADMIN_PASSWORD, null);
		assertThat(dashboard.at("/dashboard/title").asText()).isEqualTo("checkout");
		assertThat(dashboard.at("/meta/folderUid").asText()).isEqualTo(DashboardProvider.folderUid(alphaTenant));
		assertThat(dashboard.at("/meta/folderTitle").asText()).isEqualTo(alpha);
		String panels = dashboard.at("/dashboard/panels").toString();
		assertThat(panels).contains("tag_service=\\\"" + alphaService + "\\\"")
				.contains("service_id=\\\"" + alphaService + "\\\"")
				.doesNotContain("__SERVICE_ID__");

		dashboards.deleteServiceDashboard(alphaService);
		dashboards.deleteServiceDashboard(alphaService);
		assertThat(status("GET", "/api/dashboards/uid/" + DashboardProvider.dashboardUid(alphaService), "admin",
				ADMIN_PASSWORD)).isEqualTo(404);
	}

	private static String suffix() {
		return Long.toString(System.nanoTime(), 36);
	}

	private static String createUser(String login) throws Exception {
		call("POST", "/api/admin/users", "admin", ADMIN_PASSWORD,
				"{\"name\":\"%s\",\"login\":\"%s\",\"password\":\"%s\"}".formatted(login, login, USER_PASSWORD));
		return login;
	}

	private static List<String> searchAs(String login) throws Exception {
		JsonNode results = call("GET", "/api/search?type=dash-db&limit=5000", login, USER_PASSWORD, null);
		List<String> uids = new ArrayList<>();
		results.forEach(result -> uids.add(result.get("uid").asText()));
		return uids;
	}

	private static int status(String method, String path, String login) throws Exception {
		return status(method, path, login, USER_PASSWORD);
	}

	private static int status(String method, String path, String login, String password) throws Exception {
		return http.send(request(method, path, login, password, null), HttpResponse.BodyHandlers.discarding())
				.statusCode();
	}

	private static JsonNode call(String method, String path, String login, String password, String body)
			throws Exception {
		HttpResponse<String> response = http.send(request(method, path, login, password, body),
				HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).as(method + " " + path + ": " + response.body()).isBetween(200, 299);
		return json.readTree(response.body());
	}

	private static HttpRequest request(String method, String path, String login, String password, String body) {
		String credentials = Base64.getEncoder().encodeToString((login + ":" + password).getBytes(StandardCharsets.UTF_8));
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url(path)))
				.header("Authorization", "Basic " + credentials)
				.header("Content-Type", "application/json");
		return builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
				: HttpRequest.BodyPublishers.ofString(body)).build();
	}

	private static String url(String path) {
		return "http://" + grafana.getHost() + ":" + grafana.getMappedPort(3000) + path;
	}
}
