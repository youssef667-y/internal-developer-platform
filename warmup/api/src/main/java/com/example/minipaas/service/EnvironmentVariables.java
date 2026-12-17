package com.example.minipaas.service;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Rules for environment variables and secrets, which reach the container the same way: as
 * environment variables.
 */
final class EnvironmentVariables {

	static final int MAX_VARIABLES = 100;
	static final int MAX_VALUE_LENGTH = 4096;
	static final int MAX_SECRETS = 50;
	/** The Secrets Manager limit for a secret string. */
	static final int MAX_SECRET_BYTES = 65_536;

	private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
	/** ECS and the AWS SDKs read these prefixes inside the container. */
	private static final Set<String> RESERVED_PREFIXES = Set.of("AWS_", "ECS_");

	private EnvironmentVariables() {
	}

	static void validate(Map<String, String> env, Set<String> secretNames) {
		if (env.size() > MAX_VARIABLES) {
			throw new IllegalArgumentException("At most " + MAX_VARIABLES + " environment variables are allowed");
		}
		env.forEach((name, value) -> {
			validateName(name);
			if (value == null) {
				throw new IllegalArgumentException("Environment variable " + name + " has no value");
			}
			if (value.length() > MAX_VALUE_LENGTH) {
				throw new IllegalArgumentException(
						"Environment variable " + name + " is longer than " + MAX_VALUE_LENGTH + " characters");
			}
			if (secretNames.contains(name)) {
				throw new IllegalArgumentException(name + " is already a secret; remove the secret first");
			}
		});
	}

	static void validateName(String name) {
		if (name == null || !NAME.matcher(name).matches()) {
			throw new IllegalArgumentException("Invalid variable name '" + name
					+ "': use letters, digits and _, not starting with a digit, at most 128 characters");
		}
		String upper = name.toUpperCase(Locale.ROOT);
		for (String prefix : RESERVED_PREFIXES) {
			if (upper.startsWith(prefix)) {
				throw new IllegalArgumentException("Names starting with " + prefix + " are reserved by the platform");
			}
		}
	}

	static void validateSecretValue(String value) {
		if (value == null || value.isEmpty()) {
			throw new IllegalArgumentException("A secret value must not be empty");
		}
		if (value.getBytes(StandardCharsets.UTF_8).length > MAX_SECRET_BYTES) {
			throw new IllegalArgumentException("A secret value must be at most " + MAX_SECRET_BYTES + " bytes");
		}
	}
}
