package com.example.minipaas.service;

import com.example.minipaas.domain.DeploymentKind;
import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.SecretReference;
import com.example.minipaas.domain.Service;
import com.example.minipaas.provider.secrets.SecretKey;
import com.example.minipaas.provider.secrets.SecretStore;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Environment variables and secrets of a service. Both live in revisions, so every change makes a
 * new revision of the same image and deploys it ({@code kind = CONFIG}), and a rollback restores
 * them too.
 *
 * <p>Secret values are the one thing the API sends to AWS itself: they must not be stored in
 * Postgres, not even for a moment, so they cannot wait for the reconciler. The value is written to
 * the {@link SecretStore} outside any database transaction; only the returned reference (ARN and
 * version) is saved in the new revision. See ADR 0017.
 */
@org.springframework.stereotype.Service
public class ServiceConfigService {

	private final ServiceLookup lookup;
	private final Deployments deployments;
	private final SecretStore secretStore;
	private final TransactionTemplate transactions;
	private final AuditLog auditLog;

	ServiceConfigService(ServiceLookup lookup, Deployments deployments, SecretStore secretStore,
			PlatformTransactionManager transactionManager, AuditLog auditLog) {
		this.lookup = lookup;
		this.deployments = deployments;
		this.secretStore = secretStore;
		this.transactions = new TransactionTemplate(transactionManager);
		this.auditLog = auditLog;
	}

	@Transactional(readOnly = true)
	public EnvResponse env(UUID serviceId) {
		Revision desired = lookup.desiredRevision(lookup.service(serviceId));
		return new EnvResponse(serviceId, desired.getNumber(), new TreeMap<>(desired.getEnv()));
	}

	/**
	 * Replaces all plain environment variables and deploys the result.
	 */
	@Transactional
	public DeploymentResponse replaceEnv(UUID serviceId, Map<String, String> env) {
		Service service = lookup.liveService(serviceId);
		Revision desired = lookup.desiredRevision(service);
		Revision next = deployments.saveNextRevision(service, RevisionDraft.of(desired).withEnv(env));
		DeploymentResponse deployment = deployments.start(service, next, service.getReplicas(), DeploymentKind.CONFIG);
		// Names only: values may still be sensitive even when they are not secrets.
		auditLog.record("env.replace", serviceId, Map.of("names", new TreeSet<>(next.getEnv().keySet()),
				"revision", next.getNumber(), "deployment", deployment.id()));
		return deployment;
	}

	@Transactional(readOnly = true)
	public SecretsResponse secrets(UUID serviceId) {
		Revision desired = lookup.desiredRevision(lookup.service(serviceId));
		List<SecretsResponse.SecretMetadata> secrets = desired.getSecrets().entrySet().stream()
				.map(entry -> new SecretsResponse.SecretMetadata(entry.getKey(), entry.getValue().updatedAt()))
				.sorted(Comparator.comparing(SecretsResponse.SecretMetadata::name))
				.toList();
		return new SecretsResponse(serviceId, desired.getNumber(), secrets);
	}

	/**
	 * Sets a secret, creating it or writing a new version, and deploys a revision that uses it.
	 * Not transactional: the secret store is called between two short transactions, so no
	 * database transaction waits on AWS.
	 */
	public DeploymentResponse putSecret(UUID serviceId, String name, String value) {
		EnvironmentVariables.validateName(name);
		EnvironmentVariables.validateSecretValue(value);
		UUID tenantId = transactions.execute(status -> {
			Service service = lookup.liveService(serviceId);
			checkCanHoldSecret(lookup.desiredRevision(service), name);
			return service.getTenantId();
		});

		SecretReference reference = secretStore.put(new SecretKey(tenantId, serviceId, name), value);

		return transactions.execute(status -> {
			Service service = lookup.liveService(serviceId);
			Revision desired = lookup.desiredRevision(service);
			checkCanHoldSecret(desired, name);
			Map<String, SecretReference> secrets = new HashMap<>(desired.getSecrets());
			secrets.put(name, reference);
			Revision next = deployments.saveNextRevision(service, RevisionDraft.of(desired).withSecrets(secrets));
			DeploymentResponse deployment = deployments.start(service, next, service.getReplicas(), DeploymentKind.CONFIG);
			auditLog.record("secret.put", serviceId,
					Map.of("name", name, "revision", next.getNumber(), "deployment", deployment.id()));
			return deployment;
		});
	}

	/**
	 * Removes a secret from the service and deploys the result. The secret itself stays in the
	 * store, so that a rollback to an earlier revision still finds it; it is deleted with the
	 * service.
	 */
	@Transactional
	public DeploymentResponse deleteSecret(UUID serviceId, String name) {
		Service service = lookup.liveService(serviceId);
		Revision desired = lookup.desiredRevision(service);
		if (!desired.getSecrets().containsKey(name)) {
			throw new SecretNotFoundException(name);
		}
		Map<String, SecretReference> secrets = new HashMap<>(desired.getSecrets());
		secrets.remove(name);
		Revision next = deployments.saveNextRevision(service, RevisionDraft.of(desired).withSecrets(secrets));
		DeploymentResponse deployment = deployments.start(service, next, service.getReplicas(), DeploymentKind.CONFIG);
		auditLog.record("secret.delete", serviceId,
				Map.of("name", name, "revision", next.getNumber(), "deployment", deployment.id()));
		return deployment;
	}

	private static void checkCanHoldSecret(Revision desired, String name) {
		if (desired.getEnv().containsKey(name)) {
			throw new IllegalArgumentException(
					name + " is a plain environment variable; remove it before making it a secret");
		}
		if (!desired.getSecrets().containsKey(name)
				&& desired.getSecrets().size() >= EnvironmentVariables.MAX_SECRETS) {
			throw new IllegalArgumentException("At most " + EnvironmentVariables.MAX_SECRETS + " secrets are allowed");
		}
	}
}
