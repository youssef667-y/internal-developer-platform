package com.example.minipaas.provider.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.minipaas.provider.ProviderFailure;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AuthorizeSecurityGroupIngressRequest;
import software.amazon.awssdk.services.ec2.model.CreateSecurityGroupRequest;
import software.amazon.awssdk.services.ec2.model.CreateSecurityGroupResponse;
import software.amazon.awssdk.services.ec2.model.DeleteSecurityGroupRequest;
import software.amazon.awssdk.services.ec2.model.DescribeSecurityGroupsRequest;
import software.amazon.awssdk.services.ec2.model.DescribeSecurityGroupsResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.ec2.model.UserIdGroupPair;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.CreateDbInstanceRequest;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DbInstanceNotFoundException;
import software.amazon.awssdk.services.rds.model.DeleteDbInstanceRequest;
import software.amazon.awssdk.services.rds.model.DescribeDbInstancesRequest;
import software.amazon.awssdk.services.rds.model.DescribeDbInstancesResponse;
import software.amazon.awssdk.services.rds.model.Endpoint;
import software.amazon.awssdk.services.rds.model.ModifyDbInstanceRequest;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.CreateSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.CreateSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.DeleteSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DescribeSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DescribeSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;
import software.amazon.awssdk.services.secretsmanager.model.PutSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.ResourceNotFoundException;
import software.amazon.awssdk.services.secretsmanager.model.Tag;

class RdsDatabaseProviderTest {

	private static final DatabaseSpec SPEC = new DatabaseSpec(
			UUID.fromString("11111111-2222-3333-4444-555555555555"),
			UUID.fromString("00000000-0000-0000-0000-000000000001"),
			UUID.fromString("99999999-0000-0000-0000-000000000000"),
			"orders-db", "paas-orders-db-111111112222", "small");
	private static final String SECRET_ARN =
			"arn:aws:secretsmanager:eu-north-1:000000000000:secret:paas/t/addons/a-AbCdEf";
	private static final DatabaseSettings SETTINGS =
			new DatabaseSettings("eu-north-1", "vpc-1", "mini-paas-dev-addons", null, 0, null, 1);

	private final ObjectMapper json = new ObjectMapper();
	private RdsClient rds;
	private Ec2Client ec2;
	private SecretsManagerClient secrets;
	private RdsDatabaseProvider provider;

	/** Security groups by name, as EC2 would return them; the db group's rules are kept too. */
	private final Map<String, SecurityGroup> groups = new HashMap<>();
	private final AtomicReference<String> secretValue = new AtomicReference<>();
	private DescribeSecretResponse secret;
	private DBInstance instance;

	@BeforeEach
	void setUp() {
		rds = mock(RdsClient.class);
		ec2 = mock(Ec2Client.class);
		secrets = mock(SecretsManagerClient.class);
		provider = new RdsDatabaseProvider(rds, ec2, secrets, SETTINGS);

		when(rds.describeDBInstances(any(DescribeDbInstancesRequest.class))).thenAnswer(invocation -> {
			if (instance == null) {
				throw DbInstanceNotFoundException.builder().message("not found").build();
			}
			return DescribeDbInstancesResponse.builder().dbInstances(instance).build();
		});
		when(secrets.describeSecret(any(DescribeSecretRequest.class))).thenAnswer(invocation -> {
			if (secret == null) {
				throw ResourceNotFoundException.builder().message("not found").build();
			}
			return secret;
		});
		when(secrets.createSecret(any(CreateSecretRequest.class))).thenAnswer(invocation -> {
			CreateSecretRequest request = invocation.getArgument(0);
			secretValue.set(request.secretString());
			secret = ownedSecret();
			return CreateSecretResponse.builder().arn(SECRET_ARN).build();
		});
		when(secrets.getSecretValue(any(GetSecretValueRequest.class))).thenAnswer(invocation ->
				GetSecretValueResponse.builder().arn(SECRET_ARN).secretString(secretValue.get()).build());
		when(secrets.putSecretValue(any(PutSecretValueRequest.class))).thenAnswer(invocation -> {
			secretValue.set(((PutSecretValueRequest) invocation.getArgument(0)).secretString());
			return null;
		});
		when(ec2.describeSecurityGroups(any(DescribeSecurityGroupsRequest.class))).thenAnswer(invocation -> {
			DescribeSecurityGroupsRequest request = invocation.getArgument(0);
			List<SecurityGroup> found = new ArrayList<>();
			if (!request.groupIds().isEmpty()) {
				groups.values().stream().filter(group -> request.groupIds().contains(group.groupId())).forEach(found::add);
			} else {
				String name = request.filters().stream().filter(filter -> filter.name().equals("group-name"))
						.findFirst().orElseThrow().values().get(0);
				if (groups.containsKey(name)) {
					found.add(groups.get(name));
				}
			}
			return DescribeSecurityGroupsResponse.builder().securityGroups(found).build();
		});
		when(ec2.createSecurityGroup(any(CreateSecurityGroupRequest.class))).thenAnswer(invocation -> {
			CreateSecurityGroupRequest request = invocation.getArgument(0);
			String id = "sg-" + request.groupName();
			groups.put(request.groupName(), SecurityGroup.builder().groupId(id).groupName(request.groupName())
					.tags(request.tagSpecifications().get(0).tags()).build());
			return CreateSecurityGroupResponse.builder().groupId(id).build();
		});
		when(ec2.authorizeSecurityGroupIngress(any(AuthorizeSecurityGroupIngressRequest.class))).thenAnswer(invocation -> {
			AuthorizeSecurityGroupIngressRequest request = invocation.getArgument(0);
			String name = groups.values().stream().filter(group -> group.groupId().equals(request.groupId()))
					.findFirst().orElseThrow().groupName();
			groups.put(name, groups.get(name).toBuilder().ipPermissions(request.ipPermissions()).build());
			return null;
		});
	}

	@Test
	void storesTheCredentialsBeforeCreatingAPrivateEncryptedProtectedInstance() throws Exception {
		DatabaseState state = provider.ensureDatabase(SPEC, true);

		assertThat(state.status()).isEqualTo(DatabaseState.Status.CREATING);
		JsonNode credentials = json.readTree(secretValue.get());
		assertThat(credentials.get("username").asText()).isEqualTo("app");
		assertThat(credentials.get("password").asText()).matches("[A-Za-z0-9]{32}");

		ArgumentCaptor<CreateDbInstanceRequest> request = ArgumentCaptor.forClass(CreateDbInstanceRequest.class);
		verify(rds).createDBInstance(request.capture());
		CreateDbInstanceRequest sent = request.getValue();
		assertThat(sent.dbInstanceIdentifier()).isEqualTo("paas-orders-db-111111112222");
		assertThat(sent.masterUserPassword()).isEqualTo(credentials.get("password").asText());
		assertThat(sent.dbName()).isEqualTo("app_orders_db");
		assertThat(sent.publiclyAccessible()).isFalse();
		assertThat(sent.storageEncrypted()).isTrue();
		assertThat(sent.deletionProtection()).isTrue();
		assertThat(sent.dbSubnetGroupName()).isEqualTo("mini-paas-dev-addons");
		assertThat(sent.dbInstanceClass()).isEqualTo("db.t4g.micro");
		assertThat(sent.backupRetentionPeriod()).isEqualTo(1);
		assertThat(sent.vpcSecurityGroupIds()).containsExactly("sg-paas-orders-db-111111112222-db");
		assertThat(sent.tags()).extracting(tag -> tag.key() + "=" + tag.value())
				.contains("managed-by=paas", "addon=" + SPEC.addonId(), "tenant=" + SPEC.tenantId());
	}

	@Test
	void neverAsksForADatabaseNameRdsReserves() {
		DatabaseSpec db = new DatabaseSpec(SPEC.addonId(), SPEC.tenantId(), SPEC.applicationId(), "db",
				"paas-db-111111112222", "small");

		provider.ensureDatabase(db, true);

		ArgumentCaptor<CreateDbInstanceRequest> request = ArgumentCaptor.forClass(CreateDbInstanceRequest.class);
		verify(rds).createDBInstance(request.capture());
		assertThat(request.getValue().dbName()).isEqualTo("app_db");
	}

	@Test
	void letsInPostgresOnlyFromTheClientsGroup() {
		provider.ensureDatabase(SPEC, true);

		ArgumentCaptor<AuthorizeSecurityGroupIngressRequest> request =
				ArgumentCaptor.forClass(AuthorizeSecurityGroupIngressRequest.class);
		verify(ec2).authorizeSecurityGroupIngress(request.capture());
		assertThat(request.getValue().groupId()).isEqualTo("sg-paas-orders-db-111111112222-db");
		IpPermission permission = request.getValue().ipPermissions().get(0);
		assertThat(permission.fromPort()).isEqualTo(5432);
		assertThat(permission.toPort()).isEqualTo(5432);
		assertThat(permission.ipRanges()).isEmpty();
		assertThat(permission.userIdGroupPairs()).extracting(UserIdGroupPair::groupId)
				.containsExactly("sg-paas-orders-db-111111112222-clients");
	}

	@Test
	void reportsAvailableAndAddsTheConnectionStringOnce() throws Exception {
		provider.ensureDatabase(SPEC, true);
		instance = instance("available", false);

		DatabaseState state = provider.ensureDatabase(SPEC, true);

		assertThat(state.status()).isEqualTo(DatabaseState.Status.AVAILABLE);
		assertThat(state.endpoint()).isEqualTo("db.example.eu-north-1.rds.amazonaws.com:5432");
		assertThat(state.connectionSecretRef()).isEqualTo(SECRET_ARN + ":url::");
		assertThat(state.clientSecurityGroupRef()).isEqualTo("sg-paas-orders-db-111111112222-clients");
		JsonNode written = json.readTree(secretValue.get());
		assertThat(written.get("url").asText()).isEqualTo("postgresql://app:" + written.get("password").asText()
				+ "@db.example.eu-north-1.rds.amazonaws.com:5432/app_orders_db?sslmode=require");

		provider.ensureDatabase(SPEC, true);
		verify(secrets, org.mockito.Mockito.times(1)).putSecretValue(any(PutSecretValueRequest.class));
		verify(rds, org.mockito.Mockito.times(1)).createDBInstance(any(CreateDbInstanceRequest.class));
		verify(ec2, org.mockito.Mockito.times(1)).authorizeSecurityGroupIngress(any(AuthorizeSecurityGroupIngressRequest.class));
	}

	@Test
	void neverRecreatesADatabaseThatWasAvailable() {
		DatabaseState state = provider.ensureDatabase(SPEC, false);

		assertThat(state.status()).isEqualTo(DatabaseState.Status.ABSENT);
		verify(rds, never()).createDBInstance(any(CreateDbInstanceRequest.class));
		verify(secrets, never()).createSecret(any(CreateSecretRequest.class));
	}

	@Test
	void reportsAnInstanceThatCannotServe() {
		provider.ensureDatabase(SPEC, true);
		instance = instance("storage-full", false);

		DatabaseState state = provider.ensureDatabase(SPEC, true);

		assertThat(state.status()).isEqualTo(DatabaseState.Status.FAILED);
		assertThat(state.message()).isEqualTo("the instance is storage-full");
	}

	@Test
	void refusesAnInstanceWithThePlatformsNameThatIsNotThisAddons() {
		instance = instance("available", false).toBuilder()
				.tagList(software.amazon.awssdk.services.rds.model.Tag.builder().key("managed-by").value("paas").build(),
						software.amazon.awssdk.services.rds.model.Tag.builder().key("addon").value("someone-else").build())
				.build();

		assertThatThrownBy(() -> provider.ensureDatabase(SPEC, true))
				.isInstanceOf(ProviderFailure.class)
				.hasMessageContaining("not managed by the platform for this add-on");
		verify(rds, never()).createDBInstance(any(CreateDbInstanceRequest.class));
	}

	@Test
	void turnsDeletionProtectionOffThenDeletesWithTheFinalSnapshot() {
		instance = instance("available", true);

		assertThat(provider.deleteDatabase(SPEC, "paas-orders-db-111111112222-final-20261220120000")).isFalse();
		ArgumentCaptor<ModifyDbInstanceRequest> modify = ArgumentCaptor.forClass(ModifyDbInstanceRequest.class);
		verify(rds).modifyDBInstance(modify.capture());
		assertThat(modify.getValue().deletionProtection()).isFalse();
		verify(rds, never()).deleteDBInstance(any(DeleteDbInstanceRequest.class));

		instance = instance("available", false);
		assertThat(provider.deleteDatabase(SPEC, "paas-orders-db-111111112222-final-20261220120000")).isFalse();
		ArgumentCaptor<DeleteDbInstanceRequest> delete = ArgumentCaptor.forClass(DeleteDbInstanceRequest.class);
		verify(rds).deleteDBInstance(delete.capture());
		assertThat(delete.getValue().skipFinalSnapshot()).isFalse();
		assertThat(delete.getValue().finalDBSnapshotIdentifier()).isEqualTo("paas-orders-db-111111112222-final-20261220120000");
	}

	@Test
	void waitsWhileTheSecurityGroupsAreStillInUse() {
		provider.ensureDatabase(SPEC, true);
		instance = null;
		when(ec2.deleteSecurityGroup(any(DeleteSecurityGroupRequest.class))).thenThrow((Ec2Exception) Ec2Exception.builder()
				.awsErrorDetails(AwsErrorDetails.builder().errorCode("DependencyViolation").errorMessage("in use").build())
				.build());

		assertThat(provider.deleteDatabase(SPEC, "snapshot")).isFalse();
		verify(secrets, never()).deleteSecret(any(DeleteSecretRequest.class));
	}

	@Test
	void finishesBySchedulingTheCredentialsForDeletion() {
		provider.ensureDatabase(SPEC, true);
		instance = null;

		assertThat(provider.deleteDatabase(SPEC, "snapshot")).isTrue();

		verify(ec2, org.mockito.Mockito.times(2)).deleteSecurityGroup(any(DeleteSecurityGroupRequest.class));
		ArgumentCaptor<DeleteSecretRequest> request = ArgumentCaptor.forClass(DeleteSecretRequest.class);
		verify(secrets).deleteSecret(request.capture());
		assertThat(request.getValue().recoveryWindowInDays()).isEqualTo(7L);
		assertThat(request.getValue().forceDeleteWithoutRecovery()).isNull();
	}

	private DBInstance instance(String status, boolean deletionProtection) {
		return DBInstance.builder()
				.dbInstanceIdentifier(SPEC.resourceName())
				.dbInstanceStatus(status)
				.deletionProtection(deletionProtection)
				.endpoint(Endpoint.builder().address("db.example.eu-north-1.rds.amazonaws.com").port(5432).build())
				.tagList(software.amazon.awssdk.services.rds.model.Tag.builder().key("managed-by").value("paas").build(),
						software.amazon.awssdk.services.rds.model.Tag.builder().key("addon").value(SPEC.addonId().toString()).build())
				.build();
	}

	private static DescribeSecretResponse ownedSecret() {
		return DescribeSecretResponse.builder()
				.arn(SECRET_ARN)
				.tags(Tag.builder().key("managed-by").value("paas").build(),
						Tag.builder().key("addon").value(SPEC.addonId().toString()).build())
				.build();
	}
}
