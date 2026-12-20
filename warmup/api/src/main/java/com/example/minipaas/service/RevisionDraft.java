package com.example.minipaas.service;

import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.SecretReference;
import com.example.minipaas.provider.ecs.FargateTaskSize;
import java.util.Map;
import java.util.UUID;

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
		Map<String, SecretReference> secrets,
		Map<String, UUID> addons) {

	RevisionDraft {
		env = env == null ? Map.of() : Map.copyOf(env);
		secrets = secrets == null ? Map.of() : Map.copyOf(secrets);
		addons = addons == null ? Map.of() : Map.copyOf(addons);
	}

	RevisionDraft(String image, int cpu, int memory, int port, String healthCheckPath, Map<String, String> env,
			Map<String, SecretReference> secrets) {
		this(image, cpu, memory, port, healthCheckPath, env, secrets, Map.of());
	}

	static RevisionDraft of(Revision revision) {
		return new RevisionDraft(revision.getImage(), revision.getCpu(), revision.getMemory(), revision.getPort(),
				revision.getHealthCheckPath(), revision.getEnv(), revision.getSecrets(), revision.getAddons());
	}

	/**
	 * This draft with every non-null field of the deploy request applied. Secrets are kept: they
	 * change only through the secret endpoints. Add-ons too: the caller resolves the request's
	 * {@code needs} and applies them with {@link #withAddons}.
	 */
	RevisionDraft with(DeployServiceRequest request) {
		return new RevisionDraft(
				request.image() == null ? image : request.image(),
				request.cpu() == null ? cpu : request.cpu(),
				request.memory() == null ? memory : request.memory(),
				request.port() == null ? port : request.port(),
				request.healthCheckPath() == null ? healthCheckPath : request.healthCheckPath(),
				request.env() == null ? env : request.env(),
				secrets,
				addons);
	}

	RevisionDraft withEnv(Map<String, String> newEnv) {
		return new RevisionDraft(image, cpu, memory, port, healthCheckPath, newEnv, secrets, addons);
	}

	RevisionDraft withSecrets(Map<String, SecretReference> newSecrets) {
		return new RevisionDraft(image, cpu, memory, port, healthCheckPath, env, newSecrets, addons);
	}

	RevisionDraft withAddons(Map<String, UUID> newAddons) {
		return new RevisionDraft(image, cpu, memory, port, healthCheckPath, env, secrets, newAddons);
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
		addons.keySet().forEach(name -> {
			EnvironmentVariables.validateName(name);
			if (env.containsKey(name) || secrets.containsKey(name)) {
				throw new IllegalArgumentException(name + " is set by an add-on; remove the variable or secret, "
						+ "or inject the add-on under another name");
			}
		});
	}
}
