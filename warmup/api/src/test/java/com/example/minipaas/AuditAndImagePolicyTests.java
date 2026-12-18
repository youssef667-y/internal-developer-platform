package com.example.minipaas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Spec section 12: the audit log, and the allowlist of images tenants may run.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
		"reconciler.scheduling.enabled=false",
		"auth.mode=cognito",
		"auth.cognito.issuer=" + TestTokens.ISSUER,
		"auth.cognito.client-id=" + TestTokens.CLIENT_ID})
@Import({TestcontainersConfiguration.class, TestTokens.DecoderConfiguration.class})
class AuditAndImagePolicyTests {

	@LocalServerPort
	private int port;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private ObjectMapper objectMapper;

	private final TestRestTemplate restTemplate = new TestRestTemplate();

	@Test
	void everyChangeIsAuditedWithWhoMadeItButNeverWithValues() throws Exception {
		String tenant = "audit" + System.nanoTime();
		String alice = TestTokens.accessToken("alice", "tenant-" + tenant, "developer");
		String ada = TestTokens.accessToken("ada", "tenant-" + tenant, "admin");
		String vera = TestTokens.accessToken("vera", "tenant-" + tenant, "viewer");

		JsonNode created = json(call(HttpMethod.POST, "/services", alice, serviceBody("audited")));
		String id = created.get("id").asText();
		String firstRevision = created.get("desiredRevisionId").asText();
		ok(call(HttpMethod.PUT, "/services/" + id + "/env", alice, "{\"env\":{\"FEATURE\":\"distinctive-env-value\"}}"));
		ok(call(HttpMethod.PUT, "/services/" + id + "/secrets/API_KEY", alice, "{\"value\":\"distinctive-secret\"}"));
		ok(call(HttpMethod.DELETE, "/services/" + id + "/secrets/API_KEY", alice, null));
		ok(call(HttpMethod.POST, "/services/" + id + "/deploy", alice, "{\"image\":\"nginx:1.28\"}"));
		ok(call(HttpMethod.POST, "/services/" + id + "/rollback", alice, "{\"revisionId\":\"" + firstRevision + "\"}"));
		ok(call(HttpMethod.DELETE, "/services/" + id, ada, null));

		ResponseEntity<String> response = call(HttpMethod.GET, "/services/" + id + "/audit", vera, null);
		JsonNode events = json(response).get("content");
		List<String> entries = new ArrayList<>();
		events.forEach(event -> entries.add(event.get("actor").asText() + " " + event.get("action").asText()));
		assertThat(entries).as("newest first").containsExactly(
				"ada service.delete",
				"alice service.rollback",
				"alice service.deploy",
				"alice secret.delete",
				"alice secret.put",
				"alice env.replace",
				"alice service.create");
		assertThat(events.get(1).get("details").get("revision").asInt()).isEqualTo(1);
		assertThat(events.get(3).get("details").get("name").asText()).isEqualTo("API_KEY");
		assertThat(events.get(5).get("details").get("names").toString()).contains("FEATURE");
		assertThat(response.getBody())
				.doesNotContain("distinctive-secret")
				.doesNotContain("distinctive-env-value")
				.doesNotContain("arn:aws");

		// The tenant-wide log has the same entries; it is readable by every role of the tenant.
		assertThat(json(call(HttpMethod.GET, "/audit", vera, null)).get("content").toString()).contains(id);
	}

	@Test
	void theAuditLogCannotBeChangedOrErased() throws Exception {
		String token = TestTokens.accessToken("alice", "tenant-erase" + System.nanoTime(), "developer");
		String id = json(call(HttpMethod.POST, "/services", token, serviceBody("kept"))).get("id").asText();
		UUID serviceId = UUID.fromString(id);

		assertThatThrownBy(() -> jdbcTemplate.update(
				"update audit_events set actor = 'someone-else' where service_id = ?", serviceId))
				.isInstanceOf(DataAccessException.class)
				.hasMessageContaining("append-only");
		assertThatThrownBy(() -> jdbcTemplate.update("delete from audit_events where service_id = ?", serviceId))
				.isInstanceOf(DataAccessException.class)
				.hasMessageContaining("append-only");
		assertThatThrownBy(() -> jdbcTemplate.execute("truncate audit_events"))
				.isInstanceOf(DataAccessException.class)
				.hasMessageContaining("append-only");
		assertThat(jdbcTemplate.queryForObject(
				"select actor from audit_events where service_id = ?", String.class, serviceId)).isEqualTo("alice");
	}

	@Test
	void onlyAllowedImagesEnterThePlatform() throws Exception {
		String token = TestTokens.accessToken("alice", "tenant-images" + System.nanoTime(), "developer");

		ResponseEntity<String> fromElsewhere = call(HttpMethod.POST, "/services", token,
				serviceBody("miner", "evil.example.com/miner:1"));
		assertThat(fromElsewhere.getStatusCode().value()).isEqualTo(400);
		assertThat(fromElsewhere.getBody()).contains("IMAGE_NOT_ALLOWED").contains("evil.example.com/miner");
		assertThat(call(HttpMethod.POST, "/services", token, serviceBody("malformed", "nginx; rm -rf /"))
				.getBody()).contains("IMAGE_NOT_ALLOWED");

		String id = json(call(HttpMethod.POST, "/services", token, serviceBody("web", "nginx:1.28"))).get("id").asText();
		ResponseEntity<String> unofficial = call(HttpMethod.POST, "/services/" + id + "/deploy", token,
				"{\"image\":\"someone/app:1\"}");
		assertThat(unofficial.getStatusCode().value()).isEqualTo(400);
		assertThat(unofficial.getBody()).contains("IMAGE_NOT_ALLOWED");
		ok(call(HttpMethod.POST, "/services/" + id + "/deploy", token,
				"{\"image\":\"public.ecr.aws/nginx/nginx:1.27\"}"));

		assertThat(jdbcTemplate.queryForList("select image from revisions where service_id = ? order by number",
				String.class, UUID.fromString(id)))
				.as("refused images never became revisions")
				.containsExactly("nginx:1.28", "public.ecr.aws/nginx/nginx:1.27");
		assertThat(jdbcTemplate.queryForList("select action from audit_events where service_id = ? order by occurred_at",
				String.class, UUID.fromString(id)))
				.containsExactly("service.create", "service.deploy");
	}

	private ResponseEntity<String> call(HttpMethod method, String path, String token, String body) {
		HttpHeaders headers = new HttpHeaders();
		headers.setBearerAuth(token);
		if (body != null) {
			headers.set("Content-Type", "application/json");
		}
		return restTemplate.exchange("http://localhost:" + port + path, method, new HttpEntity<>(body, headers),
				String.class);
	}

	private JsonNode json(ResponseEntity<String> response) throws Exception {
		ok(response);
		return objectMapper.readTree(response.getBody());
	}

	private static void ok(ResponseEntity<String> response) {
		assertThat(response.getStatusCode().is2xxSuccessful()).as(response.getBody()).isTrue();
	}

	private static String serviceBody(String name) {
		return serviceBody(name, "nginx:1.27");
	}

	private static String serviceBody(String name, String image) {
		return """
				{"name":"%s","image":"%s","cpu":256,"memory":512,
				"port":8080,"healthCheckPath":"/","replicas":1}
				""".formatted(name, image);
	}
}
