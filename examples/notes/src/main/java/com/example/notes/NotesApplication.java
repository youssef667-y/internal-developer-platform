package com.example.notes;

import com.zaxxer.hikari.HikariDataSource;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Notes kept in PostgreSQL. Each answer names the task that served it, so a note written by one
 * task and read by its replacement shows that the data outlived the task.
 */
@SpringBootApplication
@RestController
public class NotesApplication {

	private final JdbcTemplate jdbc;
	private final String task = hostname();

	public NotesApplication(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public static void main(String[] args) {
		SpringApplication.run(NotesApplication.class, args);
	}

	@Bean
	static DataSource dataSource(@Value("${DATABASE_URL:}") String databaseUrl) {
		DatabaseUrl url = DatabaseUrl.parse(databaseUrl);
		HikariDataSource dataSource = new HikariDataSource();
		dataSource.setJdbcUrl(url.jdbcUrl());
		dataSource.setUsername(url.username());
		dataSource.setPassword(url.password());
		dataSource.setMaximumPoolSize(5);
		return dataSource;
	}

	/** The health check: answers only while the database does. */
	@GetMapping("/")
	public Map<String, Object> status() {
		Long notes = jdbc.queryForObject("select count(*) from notes", Long.class);
		return Map.of("app", "notes", "servedBy", task, "notes", notes == null ? 0 : notes);
	}

	@GetMapping("/notes")
	public Map<String, Object> list() {
		List<Map<String, Object>> notes = jdbc.queryForList(
				"select id, text, written_by as \"writtenBy\", created_at as \"createdAt\" from notes order by id");
		return Map.of("servedBy", task, "notes", notes);
	}

	@PostMapping("/notes")
	public ResponseEntity<Map<String, Object>> add(@RequestBody Map<String, String> body) {
		String text = body.get("text");
		if (text == null || text.isBlank() || text.length() > 1000) {
			return ResponseEntity.badRequest().body(Map.of("error", "text must be 1 to 1000 characters"));
		}
		Long id = jdbc.queryForObject("insert into notes (text, written_by) values (?, ?) returning id",
				Long.class, text, task);
		return ResponseEntity.status(HttpStatus.CREATED)
				.body(Map.of("id", id, "text", text, "writtenBy", task, "createdAt", Instant.now().toString()));
	}

	private static String hostname() {
		try {
			return InetAddress.getLocalHost().getHostName();
		} catch (UnknownHostException e) {
			return "unknown";
		}
	}
}
