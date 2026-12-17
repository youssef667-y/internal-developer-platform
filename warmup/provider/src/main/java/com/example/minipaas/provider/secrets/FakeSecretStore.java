package com.example.minipaas.provider.secrets;

import com.example.minipaas.domain.SecretReference;
import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * In-memory secret store for local runs and tests. It keeps every version, like Secrets Manager,
 * so tests can check which value a revision points at.
 */
public class FakeSecretStore implements SecretStore {

	private static final String ARN_PREFIX = "arn:aws:secretsmanager:fake-region:000000000000:secret:";

	private final Map<String, Map<String, String>> versions = new HashMap<>();
	private final Map<ProviderOperation, Integer> failuresRemaining = new EnumMap<>(ProviderOperation.class);

	@Override
	public synchronized SecretReference put(SecretKey key, String value) {
		failIfConfigured(ProviderOperation.PUT_SECRET);
		String versionId = UUID.randomUUID().toString();
		versions.computeIfAbsent(key.secretName(), name -> new LinkedHashMap<>()).put(versionId, value);
		return new SecretReference(ARN_PREFIX + key.secretName() + "-AbCdEf", versionId, Instant.now());
	}

	@Override
	public synchronized void deleteAll(UUID tenantId, UUID serviceId) {
		failIfConfigured(ProviderOperation.DELETE_SECRETS);
		String prefix = SecretKey.servicePrefix(tenantId, serviceId);
		versions.keySet().removeIf(name -> name.startsWith(prefix));
	}

	/**
	 * The value of the version a reference points at, or null if it is gone.
	 */
	public synchronized String value(SecretReference reference) {
		String name = reference.arn().substring(ARN_PREFIX.length(), reference.arn().length() - "-AbCdEf".length());
		Map<String, String> secretVersions = versions.get(name);
		return secretVersions == null ? null : secretVersions.get(reference.versionId());
	}

	/**
	 * Names of the service's secrets that still exist.
	 */
	public synchronized Set<String> names(UUID tenantId, UUID serviceId) {
		String prefix = SecretKey.servicePrefix(tenantId, serviceId);
		Set<String> names = new TreeSet<>();
		versions.keySet().stream()
				.filter(name -> name.startsWith(prefix))
				.forEach(name -> names.add(name.substring(prefix.length())));
		return names;
	}

	public synchronized void failNext(ProviderOperation operation) {
		failuresRemaining.merge(operation, 1, Integer::sum);
	}

	public synchronized void clearFailures() {
		failuresRemaining.clear();
	}

	private void failIfConfigured(ProviderOperation operation) {
		Integer remaining = failuresRemaining.get(operation);
		if (remaining != null && remaining > 0) {
			failuresRemaining.put(operation, remaining - 1);
			throw new ProviderFailure(operation);
		}
	}
}
