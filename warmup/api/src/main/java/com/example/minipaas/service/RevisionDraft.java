package com.example.minipaas.service;

import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.SecretReference;
import com.example.minipaas.provider.ecs.FargateTaskSize;
import java.util.Map;

/**
 * The content of a revision about to be created: usually the desired revision with some fields
 * changed.
 */
record RevisionDraft(
		String image,
		int cpu,
		int memory,
		int port,
		String healthCheckPath,
		Map<String, String> env,
		Map<String, SecretReference> secrets) {

	RevisionDraft {
		env = env == null ? Map.of() : Map.copyOf(env);
		secrets = secrets == null ? Map.of() : Map.copyOf(secrets);
	}

	static RevisionDraft of(Revision revision) {
		return new RevisionDraft(revision.getImage(), revision.getCpu(), revision.getMemory(), revision.getPort(),
				revision.getHealthCheckPath(), revision.getEnv(), revision.getSecrets());
	}

	/**
	 * This draft with every non-null field of the deploy request applied. Secrets are kept: they
	 * change only through the secret endpoints.
	 */
	RevisionDraft with(DeployServiceRequest request) {
		return new RevisionDraft(
				request.image() == null ? image : request.image(),
				request.cpu() == null ? cpu : request.cpu(),
				request.memory() == null ? memory : request.memory(),
				request.port() == null ? port : request.port(),
				request.healthCheckPath() == null ? healthCheckPath : request.healthCheckPath(),
				request.env() == null ? env : request.env(),
				secrets);
	}

	RevisionDraft withEnv(Map<String, String> newEnv) {
		return new RevisionDraft(image, cpu, memory, port, healthCheckPath, newEnv, secrets);
	}

	RevisionDraft withSecrets(Map<String, SecretReference> newSecrets) {
		return new RevisionDraft(image, cpu, memory, port, healthCheckPath, env, newSecrets);
	}

	/**
	 * Checks what bean validation on the request cannot: the Fargate size, the health check path,
	 * and environment variable and secret names.
	 */
	void validate() {
		if (image == null || image.isBlank()) {
			throw new IllegalArgumentException("image must not be blank");
		}
		if (healthCheckPath == null || !healthCheckPath.startsWith("/")) {
			throw new IllegalArgumentException("healthCheckPath must start with /");
		}
		FargateTaskSize.validate(cpu, memory);
		EnvironmentVariables.validate(env, secrets.keySet());
	}
}
