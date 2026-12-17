package com.example.minipaas;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * A throwaway Postgres for the integration tests, so they never touch the docker compose
 * database. Test classes with the same configuration share one Spring context, and so one
 * container.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

	@Bean
	@ServiceConnection
	PostgreSQLContainer<?> postgres() {
		// Same major version as docker-compose.yml.
		return new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));
	}
}
