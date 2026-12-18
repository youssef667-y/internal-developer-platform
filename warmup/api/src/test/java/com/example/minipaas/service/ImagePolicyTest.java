package com.example.minipaas.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class ImagePolicyTest {

	private static final String TENANT_REPOSITORY = "123456789012.dkr.ecr.eu-north-1.amazonaws.com/paas-tenant-services";

	private final ImagePolicy policy = new ImagePolicy(List.of("docker.io/library/", "public.ecr.aws/", TENANT_REPOSITORY));

	@Test
	void referencesAreReadTheWayDockerReadsThem() {
		assertThat(ImagePolicy.normalize("nginx")).isEqualTo("docker.io/library/nginx");
		assertThat(ImagePolicy.normalize("nginx:1.28")).isEqualTo("docker.io/library/nginx:1.28");
		assertThat(ImagePolicy.normalize("someone/app:1")).isEqualTo("docker.io/someone/app:1");
		assertThat(ImagePolicy.normalize("index.docker.io/nginx")).isEqualTo("docker.io/library/nginx");
		assertThat(ImagePolicy.normalize("registry-1.docker.io/someone/app")).isEqualTo("docker.io/someone/app");
		assertThat(ImagePolicy.normalize("localhost:5000/app")).isEqualTo("localhost:5000/app");
		assertThat(ImagePolicy.normalize("ghcr.io/org/app:2")).isEqualTo("ghcr.io/org/app:2");
	}

	@Test
	void allowedRegistriesAndTheTenantRepositoryPass() {
		for (String image : List.of(
				"nginx",
				"nginx:1.28",
				"docker.io/library/nginx:1.28-alpine",
				"public.ecr.aws/nginx/nginx:1.27",
				TENANT_REPOSITORY + ":abc123",
				TENANT_REPOSITORY + "@sha256:" + "a".repeat(64),
				"nginx:1.28@sha256:" + "b".repeat(64))) {
			assertThatCode(() -> policy.check(image)).as(image).doesNotThrowAnyException();
		}
	}

	@Test
	void everythingElseIsRefused() {
		for (String image : List.of(
				"someone/cryptominer:latest",           // Docker Hub, but not an official image
				"ghcr.io/org/app:1",
				"evil.example.com/library/nginx:1.28",
				TENANT_REPOSITORY + "-other:1",          // a repository whose name merely starts the same
				"123456789012.dkr.ecr.eu-north-1.amazonaws.com/another-repo:1")) {
			assertThatThrownBy(() -> policy.check(image)).as(image)
					.isInstanceOf(ImageNotAllowedException.class)
					.hasMessageContaining("not allowed");
		}
	}

	@Test
	void malformedReferencesAreRefusedBeforeAnyMatching() {
		for (String image : List.of("nginx;rm -rf /", "nginx 1.28", "NGINX:1", "nginx:", "/nginx", "nginx@sha256:short",
				"nginx:" + "x".repeat(300))) {
			assertThatThrownBy(() -> policy.check(image)).as(image)
					.isInstanceOf(ImageNotAllowedException.class)
					.hasMessageContaining("not a valid image reference");
		}
	}

	@Test
	void aWildcardAllowsAnyWellFormedImage() {
		ImagePolicy open = new ImagePolicy(List.of("*"));
		assertThatCode(() -> open.check("ghcr.io/org/app:1")).doesNotThrowAnyException();
		assertThatThrownBy(() -> open.check("bad image")).isInstanceOf(ImageNotAllowedException.class);
	}
}
