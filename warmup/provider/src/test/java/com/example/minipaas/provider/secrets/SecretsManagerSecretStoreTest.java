package com.example.minipaas.provider.secrets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.minipaas.domain.SecretReference;
import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.CreateSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.CreateSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.DeleteSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DescribeSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DescribeSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.FilterNameStringType;
import software.amazon.awssdk.services.secretsmanager.model.ListSecretsRequest;
import software.amazon.awssdk.services.secretsmanager.model.ListSecretsResponse;
import software.amazon.awssdk.services.secretsmanager.model.PutSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.PutSecretValueResponse;
import software.amazon.awssdk.services.secretsmanager.model.ResourceExistsException;
import software.amazon.awssdk.services.secretsmanager.model.ResourceNotFoundException;
import software.amazon.awssdk.services.secretsmanager.model.SecretListEntry;
import software.amazon.awssdk.services.secretsmanager.model.SecretsManagerException;
import software.amazon.awssdk.services.secretsmanager.model.Tag;

class SecretsManagerSecretStoreTest {

	private static final UUID TENANT = UUID.fromString("00000000-0000-0000-0000-000000000001");
	private static final UUID SERVICE = UUID.fromString("11111111-1111-1111-1111-111111111111");
	private static final SecretKey KEY = new SecretKey(TENANT, SERVICE, "DB_PASSWORD");
	private static final String NAME = "paas/" + TENANT + "/" + SERVICE + "/DB_PASSWORD";
	private static final String ARN = "arn:aws:secretsmanager:eu-north-1:000000000000:secret:" + NAME + "-AbCdEf";

	private SecretsManagerClient client;
	private SecretsManagerSecretStore store;

	@BeforeEach
	void setUp() {
		client = mock(SecretsManagerClient.class);
		store = new SecretsManagerSecretStore(client);
	}

	@Test
	void namesSecretsByTenantServiceAndName() {
		assertThat(KEY.secretName()).isEqualTo(NAME);
	}

	@Test
	void createsTheSecretWithPlatformTagsOnFirstUse() {
		when(client.describeSecret(any(DescribeSecretRequest.class))).thenThrow(notFound());
		when(client.createSecret(any(CreateSecretRequest.class)))
				.thenReturn(CreateSecretResponse.builder().arn(ARN).versionId("v1").build());

		SecretReference reference = store.put(KEY, "s3cr3t");

		assertThat(reference.arn()).isEqualTo(ARN);
		assertThat(reference.versionId()).isEqualTo("v1");
		ArgumentCaptor<CreateSecretRequest> request = ArgumentCaptor.forClass(CreateSecretRequest.class);
		verify(client).createSecret(request.capture());
		assertThat(request.getValue().name()).isEqualTo(NAME);
		assertThat(request.getValue().secretString()).isEqualTo("s3cr3t");
		assertThat(tags(request.getValue().tags()))
				.containsEntry("managed-by", "paas")
				.containsEntry("tenant", TENANT.toString())
				.containsEntry("service", SERVICE.toString());
	}

	@Test
	void writesANewVersionOfAnExistingSecret() {
		when(client.describeSecret(any(DescribeSecretRequest.class))).thenReturn(owned(null));
		when(client.putSecretValue(any(PutSecretValueRequest.class)))
				.thenReturn(PutSecretValueResponse.builder().arn(ARN).versionId("v2").build());

		assertThat(store.put(KEY, "rotated").versionId()).isEqualTo("v2");

		ArgumentCaptor<PutSecretValueRequest> request = ArgumentCaptor.forClass(PutSecretValueRequest.class);
		verify(client).putSecretValue(request.capture());
		assertThat(request.getValue().secretId()).isEqualTo(ARN);
		verify(client, never()).createSecret(any(CreateSecretRequest.class));
	}

	@Test
	void writesAVersionWhenAConcurrentRequestCreatedTheSecretFirst() {
		when(client.describeSecret(any(DescribeSecretRequest.class))).thenThrow(notFound()).thenReturn(owned(null));
		when(client.createSecret(any(CreateSecretRequest.class)))
				.thenThrow(ResourceExistsException.builder().message("exists").build());
		when(client.putSecretValue(any(PutSecretValueRequest.class)))
				.thenReturn(PutSecretValueResponse.builder().arn(ARN).versionId("v2").build());

		assertThat(store.put(KEY, "value").versionId()).isEqualTo("v2");
	}

	@Test
	void refusesASecretThatThePlatformDoesNotOwn() {
		when(client.describeSecret(any(DescribeSecretRequest.class))).thenReturn(DescribeSecretResponse.builder()
				.arn(ARN).name(NAME).tags(Tag.builder().key("owner").value("someone-else").build()).build());

		assertThatThrownBy(() -> store.put(KEY, "value"))
				.isInstanceOf(ProviderFailure.class)
				.hasMessageContaining("not managed by the platform");
		verify(client, never()).putSecretValue(any(PutSecretValueRequest.class));
	}

	@Test
	void refusesASecretScheduledForDeletion() {
		when(client.describeSecret(any(DescribeSecretRequest.class))).thenReturn(owned(Instant.now()));

		assertThatThrownBy(() -> store.put(KEY, "value"))
				.isInstanceOf(ProviderFailure.class)
				.hasMessageContaining("scheduled for deletion");
	}

	@Test
	void awsErrorsBecomeProviderFailures() {
		when(client.describeSecret(any(DescribeSecretRequest.class))).thenThrow(SecretsManagerException.builder()
				.awsErrorDetails(AwsErrorDetails.builder().errorCode("ThrottlingException").errorMessage("Rate exceeded")
						.build())
				.build());

		assertThatThrownBy(() -> store.put(KEY, "value"))
				.isInstanceOf(ProviderFailure.class)
				.hasMessage("PUT_SECRET failed: ThrottlingException: Rate exceeded")
				.satisfies(failure -> assertThat(((ProviderFailure) failure).operation())
						.isEqualTo(ProviderOperation.PUT_SECRET));
	}

	@Test
	void deletesOnlyTheServicesOwnSecretsWithARecoveryWindowAcrossPages() {
		String prefix = "paas/" + TENANT + "/" + SERVICE + "/";
		when(client.listSecrets(any(ListSecretsRequest.class)))
				.thenReturn(ListSecretsResponse.builder()
						.secretList(entry(prefix + "A", SERVICE), entry(prefix.toUpperCase() + "B", SERVICE))
						.nextToken("page-2")
						.build())
				.thenReturn(ListSecretsResponse.builder()
						.secretList(entry(prefix + "C", UUID.randomUUID()), entry(prefix + "D", SERVICE))
						.build());

		store.deleteAll(TENANT, SERVICE);

		ArgumentCaptor<ListSecretsRequest> list = ArgumentCaptor.forClass(ListSecretsRequest.class);
		verify(client, times(2)).listSecrets(list.capture());
		assertThat(list.getAllValues().get(0).filters().get(0).key()).isEqualTo(FilterNameStringType.NAME);
		assertThat(list.getAllValues().get(0).filters().get(0).values()).containsExactly(prefix);
		assertThat(list.getAllValues().get(1).nextToken()).isEqualTo("page-2");
		ArgumentCaptor<DeleteSecretRequest> deleted = ArgumentCaptor.forClass(DeleteSecretRequest.class);
		verify(client, times(2)).deleteSecret(deleted.capture());
		assertThat(deleted.getAllValues()).extracting(DeleteSecretRequest::secretId)
				.containsExactly("arn:" + prefix + "A", "arn:" + prefix + "D");
		assertThat(deleted.getAllValues()).extracting(DeleteSecretRequest::recoveryWindowInDays)
				.containsOnly(SecretsManagerSecretStore.RECOVERY_WINDOW_DAYS);
	}

	private static DescribeSecretResponse owned(Instant deletedDate) {
		return DescribeSecretResponse.builder()
				.arn(ARN)
				.name(NAME)
				.deletedDate(deletedDate)
				.tags(Tag.builder().key("managed-by").value("paas").build(),
						Tag.builder().key("service").value(SERVICE.toString()).build())
				.build();
	}

	private static SecretListEntry entry(String name, UUID owner) {
		return SecretListEntry.builder()
				.arn("arn:" + name)
				.name(name)
				.tags(Tag.builder().key("managed-by").value("paas").build(),
						Tag.builder().key("service").value(owner.toString()).build())
				.build();
	}

	private static ResourceNotFoundException notFound() {
		return ResourceNotFoundException.builder().message("not found").build();
	}

	private static Map<String, String> tags(List<Tag> tags) {
		return tags.stream().collect(Collectors.toMap(Tag::key, Tag::value));
	}
}
