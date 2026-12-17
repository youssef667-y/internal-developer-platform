package com.example.minipaas.provider.dashboards;

import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/**
 * Manages tenant folders and per-service dashboards through Grafana's HTTP API, as a service
 * account or user with the Admin role.
 *
 * <p>Isolation: every tenant folder's permissions are replaced by a single grant, View for the
 * tenant's team, so the organization's Viewer and Editor roles see nothing in it. Grafana admins
 * keep access. Users get into a team through {@link #grantTenantAccess}.
 */
public class GrafanaDashboardProvider implements DashboardProvider {

	static final int PERMISSION_VIEW = 1;
	private static final Duration TIMEOUT = Duration.ofSeconds(10);

	private final URI baseUrl;
	private final String authorization;
	private final String template;
	private final HttpClient http;
	private final ObjectMapper json = new ObjectMapper();

	/**
	 * Authenticates with a service account token.
	 *
	 * @param template the dashboard JSON, with the placeholders {@code __DASHBOARD_UID__},
	 *                 {@code __SERVICE_ID__}, {@code __TENANT_ID__} and {@code __SERVICE_NAME__}
	 */
	public static GrafanaDashboardProvider withToken(String baseUrl, String token, String template) {
		return new GrafanaDashboardProvider(baseUrl, "Bearer " + token, template);
	}

	/**
	 * Authenticates as a Grafana admin user, for deployments where the admin password is generated
	 * with the infrastructure and no service account exists yet.
	 */
	public static GrafanaDashboardProvider withBasicAuth(String baseUrl, String user, String password,
			String template) {
		String credentials = Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
		return new GrafanaDashboardProvider(baseUrl, "Basic " + credentials, template);
	}

	private GrafanaDashboardProvider(String baseUrl, String authorization, String template) {
		this.baseUrl = URI.create(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/");
		this.authorization = authorization;
		this.template = template;
		this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
	}

	@Override
	public boolean enabled() {
		return true;
	}

	@Override
	public void ensureServiceDashboard(DashboardSpec spec) {
		long teamId = ensureTeam(DashboardProvider.teamName(spec.tenantName()));
		String folderUid = ensureFolder(spec.tenantId(), spec.tenantName());
		restrictFolderTo(folderUid, teamId);

		ObjectNode dashboard = (ObjectNode) parse(template
				.replace("__DASHBOARD_UID__", DashboardProvider.dashboardUid(spec.serviceId()))
				.replace("__SERVICE_ID__", spec.serviceId().toString())
				.replace("__TENANT_ID__", spec.tenantId().toString()));
		dashboard.put("title", spec.serviceName());
		dashboard.putNull("id");
		ObjectNode body = json.createObjectNode();
		body.set("dashboard", dashboard);
		body.put("folderUid", folderUid);
		body.put("overwrite", true);
		body.put("message", "Updated by the Mini-PaaS control plane");
		send("POST", "api/dashboards/db", body, 200);
	}

	@Override
	public void deleteServiceDashboard(UUID serviceId) {
		send("DELETE", "api/dashboards/uid/" + DashboardProvider.dashboardUid(serviceId), null, 200, 404);
	}

	@Override
	public boolean grantTenantAccess(String tenantName, String login) {
		Optional<Long> userId = userId(login);
		if (userId.isEmpty()) {
			return false;
		}
		String ownTeam = DashboardProvider.teamName(tenantName);
		long ownTeamId = ensureTeam(ownTeam);
		boolean member = false;
		// Leave every other tenant's team: a user moved to another team must lose the old folder.
		// Only organization-level endpoints are used, so an org Admin service account is enough.
		JsonNode teams = send("GET", "api/teams/search?perpage=1000&query=tenant-", null, 200).body().path("teams");
		for (JsonNode team : teams) {
			String name = team.path("name").asText();
			if (!name.startsWith("tenant-")) {
				continue;
			}
			long teamId = team.path("id").asLong();
			if (!isMember(teamId, userId.get())) {
				continue;
			}
			if (name.equals(ownTeam)) {
				member = true;
			} else {
				send("DELETE", "api/teams/" + teamId + "/members/" + userId.get(), null, 200, 404);
			}
		}
		if (!member) {
			send("POST", "api/teams/" + ownTeamId + "/members", json.createObjectNode().put("userId", userId.get()),
					200);
		}
		return true;
	}

	private boolean isMember(long teamId, long userId) {
		for (JsonNode member : send("GET", "api/teams/" + teamId + "/members", null, 200).body()) {
			if (member.path("userId").asLong() == userId) {
				return true;
			}
		}
		return false;
	}

	private long ensureTeam(String name) {
		JsonNode found = send("GET", "api/teams/search?name=" + encode(name), null, 200).body();
		for (JsonNode team : found.path("teams")) {
			if (name.equals(team.path("name").asText())) {
				return team.path("id").asLong();
			}
		}
		Response created = send("POST", "api/teams", json.createObjectNode().put("name", name), 200, 409);
		if (created.status() == 409) {
			// Created concurrently by another control plane instance.
			return ensureTeam(name);
		}
		return created.body().path("teamId").asLong();
	}

	private String ensureFolder(UUID tenantId, String tenantName) {
		String uid = DashboardProvider.folderUid(tenantId);
		if (send("GET", "api/folders/" + uid, null, 200, 404).status() == 404) {
			ObjectNode body = json.createObjectNode().put("uid", uid).put("title", tenantName);
			send("POST", "api/folders", body, 200, 409, 412);
		}
		return uid;
	}

	private void restrictFolderTo(String folderUid, long teamId) {
		ArrayNode items = json.createArrayNode();
		items.addObject().put("teamId", teamId).put("permission", PERMISSION_VIEW);
		ObjectNode body = json.createObjectNode();
		body.set("items", items);
		send("POST", "api/folders/" + folderUid + "/permissions", body, 200);
	}

	private Optional<Long> userId(String login) {
		JsonNode users = send("GET", "api/org/users/lookup?limit=100&query=" + encode(login), null, 200).body();
		for (JsonNode user : users) {
			if (login.equals(user.path("login").asText())) {
				return Optional.of(user.path("userId").asLong());
			}
		}
		return Optional.empty();
	}

	private Response send(String method, String path, JsonNode body, int... expected) {
		HttpRequest.Builder request = HttpRequest.newBuilder(baseUrl.resolve(path))
				.timeout(TIMEOUT)
				.header("Authorization", authorization)
				.header("Accept", "application/json");
		if (body != null) {
			request.header("Content-Type", "application/json")
					.method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
		} else {
			request.method(method, HttpRequest.BodyPublishers.noBody());
		}
		HttpResponse<String> response;
		try {
			response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
		} catch (IOException exception) {
			throw new ProviderFailure(ProviderOperation.DASHBOARDS, "Grafana unreachable: " + exception.getMessage(),
					exception);
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			throw new ProviderFailure(ProviderOperation.DASHBOARDS, "interrupted", exception);
		}
		for (int status : expected) {
			if (response.statusCode() == status) {
				return new Response(status, response.body().isBlank() ? json.createObjectNode() : parse(response.body()));
			}
		}
		// Grafana's error bodies do not contain the token; keep them short anyway.
		String detail = response.body().length() > 200 ? response.body().substring(0, 200) : response.body();
		throw new ProviderFailure(ProviderOperation.DASHBOARDS,
				method + " " + path.replaceAll("\\?.*", "") + " returned " + response.statusCode() + ": " + detail);
	}

	private JsonNode parse(String text) {
		try {
			return json.readTree(text);
		} catch (IOException exception) {
			throw new ProviderFailure(ProviderOperation.DASHBOARDS, "unexpected response: " + exception.getMessage(),
					exception);
		}
	}

	private static String encode(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

	private record Response(int status, JsonNode body) {
	}
}
