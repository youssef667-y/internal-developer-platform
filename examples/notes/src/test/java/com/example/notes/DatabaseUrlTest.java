package com.example.notes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class DatabaseUrlTest {

	@Test
	void splitsTheCredentialsOutOfTheUrl() {
		DatabaseUrl url = DatabaseUrl.parse(
				"postgresql://app:p%40ss@db.example.eu-north-1.rds.amazonaws.com:5432/shop_db?sslmode=require");

		assertThat(url.jdbcUrl())
				.isEqualTo("jdbc:postgresql://db.example.eu-north-1.rds.amazonaws.com:5432/shop_db?sslmode=require");
		assertThat(url.username()).isEqualTo("app");
		assertThat(url.password()).isEqualTo("p@ss");
		assertThat(url.toString()).doesNotContain("p@ss");
	}

	@Test
	void explainsAMissingUrl() {
		assertThatThrownBy(() -> DatabaseUrl.parse(""))
				.hasMessageContaining("DATABASE_URL is not set");
	}
}
