package com.example.minipaas.provider.secrets;

import com.example.minipaas.domain.SecretReference;
import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import com.example.minipaas.provider.aws.AwsCalls;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClientBuilder;
import software.amazon.awssdk.services.secretsmanager.model.CreateSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.CreateSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.DeleteSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DescribeSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DescribeSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.Filter;
import software.amazon.awssdk.services.secretsmanager.model.FilterNameStringType;
import software.amazon.awssdk.services.secretsmanager.model.ListSecretsRequest;
import software.amazon.awssdk.services.secretsmanager.model.ListSecretsResponse;
import software.amazon.awssdk.services.secretsmanager.model.PutSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.PutSecretValueResponse;
import software.amazon.awssdk.services.secretsmanager.model.ResourceExistsException;
import software.amazon.awssdk.services.secretsmanager.model.ResourceNotFoundException;
import software.amazon.awssdk.services.secretsmanager.model.SecretListEntry;
import software.amazon.awssdk.services.secretsmanager.model.Tag;

/**
 * Keeps tenant secrets in AWS Secrets Manager, one secret per service and name, encrypted with
 * the account's default {@code aws/secretsmanager} key. Secrets are tagged like every other
 * platform resource ({@code managed-by=paas}, {@code tenant}, {@code service}), and the store
 * refuses to write to a secret with a platform name that it does not own.
 *
 * <p>Deleting a service schedules its secrets for deletion with a {@value #RECOVERY_WINDOW_DAYS}-day
 * recovery window rather than deleting them at once, so a mistaken delete can be undone.
 */
public class SecretsManagerSecretStore implements SecretStore, AutoCloseable {

	static final long RECOVERY_WINDOW_DAYS = 7;
	static final String TAG_MANAGED_BY = "managed-by";
	static final String TAG_TENANT = "tenant";
	static final String TAG_SERVICE = "service";
	static final String MANAGED_BY = "paas";

	private final SecretsManagerClient client;

	/**
	 * Builds a client from the default credential chain; a blank region means the SDK's default
	 * region chain.
	 */
	public static SecretsManagerSecretStore forRegion(String region) {
		return new SecretsManagerSecretStore(buildClient(region));
	}

	public SecretsManagerSecretStore(SecretsManagerClient client) {
		this.client = client;
	}

	@Override
	public SecretReference put(SecretKey key, String value) {
		return call(ProviderOperation.PUT_SECRET, () -> {
			Optional<DescribeSecretResponse> existing = describe(key.secretName());
			if (existing.isEmpty()) {
				try {
					CreateSecretResponse created = client.createSecret(CreateSecretRequest.builder()
							.name(key.secretName())
							.description("Mini-PaaS secret " + key.name() + " of service " + key.serviceId())
							.secretString(value)
							.tags(tags(key))
							.build());
					return reference(created.arn(), created.versionId());
				} catch (ResourceExistsException raced) {
					// Created by a concurrent request: write a new version of it instead.
					existing = describe(key.secretName());
					if (existing.isEmpty()) {
						throw raced;
					}
				}
			}
			return putVersion(key, existing.get(), value);
		});
	}

	@Override
	public void deleteAll(UUID tenantId, UUID serviceId) {
		call(ProviderOperation.DELETE_SECRETS, () -> {
			String prefix = SecretKey.servicePrefix(tenantId, serviceId);
			// Secrets already scheduled for deletion are not listed, so repeating this is a no-op.
			String nextToken = null;
			do {
				ListSecretsResponse page = client.listSecrets(ListSecretsRequest.builder()
						.filters(Filter.builder().key(FilterNameStringType.NAME).values(prefix).build())
						.nextToken(nextToken)
						.build());
				for (SecretListEntry secret : page.secretList()) {
					// The name filter is a case-insensitive prefix match, so check exactly.
					if (secret.name().startsWith(prefix) && ownedBy(serviceId, tagMap(secret.tags()))) {
						client.deleteSecret(DeleteSecretRequest.builder()
								.secretId(secret.arn())
								.recoveryWindowInDays(RECOVERY_WINDOW_DAYS)
								.build());
					}
				}
				nextToken = page.nextToken();
			} while (nextToken != null);
			return null;
		});
	}

	@Override
	public void close() {
		client.close();
	}

	private SecretReference putVersion(SecretKey key, DescribeSecretResponse secret, String value) {
		if (!ownedBy(key.serviceId(), tagMap(secret.tags()))) {
			throw new ProviderFailure(ProviderOperation.PUT_SECRET,
					"Secret " + key.secretName() + " exists but is not managed by the platform for this service");
		}
		if (secret.deletedDate() != null) {
			throw new ProviderFailure(ProviderOperation.PUT_SECRET,
					"Secret " + key.secretName() + " is scheduled for deletion");
		}
		PutSecretValueResponse written = client.putSecretValue(PutSecretValueRequest.builder()
				.secretId(secret.arn())
				.secretString(value)
				.build());
		return reference(written.arn(), written.versionId());
	}

	private Optional<DescribeSecretResponse> describe(String name) {
		try {
			return Optional.of(client.describeSecret(DescribeSecretRequest.builder().secretId(name).build()));
		} catch (ResourceNotFoundException notFound) {
			return Optional.empty();
		}
	}

	private static SecretReference reference(String arn, String versionId) {
		return new SecretReference(arn, versionId, Instant.now());
	}

	private static boolean ownedBy(UUID serviceId, Map<String, String> tags) {
		return MANAGED_BY.equals(tags.get(TAG_MANAGED_BY)) && serviceId.toString().equals(tags.get(TAG_SERVICE));
	}

	private static List<Tag> tags(SecretKey key) {
		return List.of(
				Tag.builder().key(TAG_MANAGED_BY).value(MANAGED_BY).build(),
				Tag.builder().key(TAG_TENANT).value(key.tenantId().toString()).build(),
				Tag.builder().key(TAG_SERVICE).value(key.serviceId().toString()).build());
	}

	private static Map<String, String> tagMap(List<Tag> tags) {
		return tags == null
				? Map.of()
				: tags.stream().collect(Collectors.toMap(Tag::key, Tag::value, (first, second) -> first));
	}

	private static <T> T call(ProviderOperation operation, Supplier<T> action) {
		try {
			return action.get();
		} catch (SdkException exception) {
			throw new ProviderFailure(operation, AwsCalls.errorMessage(exception), exception);
		}
	}

	private static SecretsManagerClient buildClient(String region) {
		SecretsManagerClientBuilder builder = SecretsManagerClient.builder()
				.overrideConfiguration(AwsCalls::configure);
		if (region != null && !region.isBlank()) {
			builder.region(Region.of(region));
		}
		return builder.build();
	}
}
