package com.example.minipaas.provider.ecs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class EcsSettingsTest {

	@Test
	void acceptsTerraformOutputs() {
		EcsSettings settings = settings("/mini-paas-dev/services");

		assertThat(settings.logGroup()).isEqualTo("/mini-paas-dev/services");
		assertThat(settings.hasRegion()).isTrue();
		assertThat(settings.baseDomain()).isEqualTo("paas.local");
	}

	@Test
	void rejectsAnInvalidBaseDomain() {
		assertThatThrownBy(() -> new EcsSettings("eu-north-1", "cluster", List.of("subnet"), List.of("sg"), "role",
				"/logs", true, "vpc", "listener", "not a domain"))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void rejectsALogGroupNameThatAwsWouldRefuse() {
		// What a Git Bash shell turns "/mini-paas-dev/services" into when passing it to Java.
		assertThatThrownBy(() -> settings("C:/Program Files/Git/mini-paas-dev/services"))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("not a valid CloudWatch Logs group name");
	}

	@Test
	void requiresSubnetsAndSecurityGroups() {
		assertThatThrownBy(() -> new EcsSettings("eu-north-1", "cluster", List.of(), List.of("sg"), "role", "/logs", true, "vpc", "listener", null))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new EcsSettings("eu-north-1", "cluster", List.of("subnet"), List.of(), "role", "/logs", true, "vpc", "listener", null))
				.isInstanceOf(IllegalArgumentException.class);
	}

	private static EcsSettings settings(String logGroup) {
		return new EcsSettings("eu-north-1", "mini-paas-dev", List.of("subnet-a"), List.of("sg-tasks"),
				"arn:aws:iam::000000000000:role/execution", logGroup, true, "vpc-1", "arn:listener", null);
	}
}
