package com.example.minipaas.provider.database;

import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import com.example.minipaas.provider.aws.AwsCalls;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.Ec2ClientBuilder;
import software.amazon.awssdk.services.ec2.model.AuthorizeSecurityGroupIngressRequest;
import software.amazon.awssdk.services.ec2.model.CreateSecurityGroupRequest;
import software.amazon.awssdk.services.ec2.model.DeleteSecurityGroupRequest;
import software.amazon.awssdk.services.ec2.model.DescribeSecurityGroupsRequest;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.ec2.model.TagSpecification;
import software.amazon.awssdk.services.ec2.model.UserIdGroupPair;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.RdsClientBuilder;
import software.amazon.awssdk.services.rds.model.CreateDbInstanceRequest;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DbInstanceAlreadyExistsException;
import software.amazon.awssdk.services.rds.model.DbInstanceNotFoundException;
import software.amazon.awssdk.services.rds.model.DeleteDbInstanceRequest;
import software.amazon.awssdk.services.rds.model.DescribeDbInstancesRequest;
import software.amazon.awssdk.services.rds.model.InvalidDbInstanceStateException;
import software.amazon.awssdk.services.rds.model.ModifyDbInstanceRequest;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClientBuilder;
import software.amazon.awssdk.services.secretsmanager.model.CreateSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DeleteSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DescribeSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DescribeSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.PutSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.ResourceExistsException;
import software.amazon.awssdk.services.secretsmanager.model.ResourceNotFoundException;

/**
 * PostgreSQL add-ons on RDS, one instance each (ADR 0021). Every call does what is missing and
 * at most one slow step:
 * <ol>
 *   <li>the credentials: a generated password in a Secrets Manager secret, written before the
 *       instance exists so that a crash cannot lose it;</li>
 *   <li>two security groups: {@code <name>-clients}, which services that need the database
 *       carry, and {@code <name>-db}, which lets in PostgreSQL from that group only;</li>
 *   <li>the instance: private, encrypted, deletion protection on;</li>
 *   <li>once it is available, the connection string, added to the same secret.</li>
 * </ol>
 * Deleting turns deletion protection off, deletes the instance with a final snapshot, then the
 * security groups, and schedules the secret for deletion.
 *
 * <p>Every resource is tagged {@code managed-by=paas}, {@code tenant}, {@code application} and
 * {@code addon}, and the provider refuses to touch one with the platform's name that is not
 * tagged as this add-on's.
 */
public class RdsDatabaseProvider implements DatabaseProvider, AutoCloseable {

	static final String TAG_MANAGED_BY = "managed-by";
	static final String MANAGED_BY = "paas";
	static final String TAG_TENANT = "tenant";
	static final String TAG_APPLICATION = "application";
	static final String TAG_ADDON = "addon";
	static final String MASTER_USERNAME = "app";
	static final int PORT = 5432;
	static final long RECOVERY_WINDOW_DAYS = 7;
	/** The JSON key of the connection string in the secret, which ECS injects. */
	static final String URL_KEY = "url";

	/** Statuses in which an instance with an endpoint serves connections, or soon will again. */
	private static final Set<String> SERVING = Set.of("available", "backing-up", "modifying", "rebooting",
			"configuring-enhanced-monitoring", "configuring-iam-database-auth", "configuring-log-exports",
			"storage-optimization", "storage-config-upgrade", "maintenance", "upgrading", "renaming",
			"resetting-master-credentials");
	private static final String ALPHANUMERIC = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

	private final RdsClient rds;
	private final Ec2Client ec2;
	private final SecretsManagerClient secrets;
	private final DatabaseSettings settings;
	private final ObjectMapper json = new ObjectMapper();
	private final SecureRandom random = new SecureRandom();

	/** Builds the clients from the default credential chain. */
	public static RdsDatabaseProvider forSettings(DatabaseSettings settings) {
		RdsClientBuilder rds = RdsClient.builder().overrideConfiguration(AwsCalls::configure);
		Ec2ClientBuilder ec2 = Ec2Client.builder().overrideConfiguration(AwsCalls::configure);
		SecretsManagerClientBuilder secrets = SecretsManagerClient.builder().overrideConfiguration(AwsCalls::configure);
		if (settings.hasRegion()) {
			Region region = Region.of(settings.region());
			rds.region(region);
			ec2.region(region);
			secrets.region(region);
		}
		return new RdsDatabaseProvider(rds.build(), ec2.build(), secrets.build(), settings);
	}

	public RdsDatabaseProvider(RdsClient rds, Ec2Client ec2, SecretsManagerClient secrets, DatabaseSettings settings) {
		this.rds = rds;
		this.ec2 = ec2;
		this.secrets = secrets;
		this.settings = settings;
	}

	@Override
	public DatabaseState ensureDatabase(DatabaseSpec spec, boolean createInstance) {
		ProviderOperation operation = ProviderOperation.ENSURE_DATABASE;
		return call(operation, () -> {
			Optional<DBInstance> instance = describeInstance(spec.resourceName());
			if (instance.isEmpty() && !createInstance) {
				return DatabaseState.of(DatabaseState.Status.ABSENT, "instance " + spec.resourceName() + " not found");
			}
			instance.ifPresent(found -> requireOwned(spec, rdsTags(found), operation, "RDS instance " + spec.resourceName()));

			Optional<DescribeSecretResponse> secret = describeSecret(secretName(spec));
			if (secret.isEmpty() && instance.isPresent()) {
				return DatabaseState.of(DatabaseState.Status.FAILED,
						"the credentials secret " + secretName(spec) + " is missing");
			}
			String secretArn = secret.isPresent() ? ownedSecret(spec, secret.get(), operation) : createCredentials(spec);
			String clients = ensureSecurityGroup(spec, clientsGroupName(spec),
					"Clients of add-on " + spec.name() + ": services that need it carry this group");
			String database = ensureSecurityGroup(spec, databaseGroupName(spec),
					"Add-on " + spec.name() + ": PostgreSQL from its clients group only");
			ensureIngress(database, clients);

			if (instance.isEmpty()) {
				createInstance(spec, database, readCredentials(secretArn));
				return DatabaseState.of(DatabaseState.Status.CREATING, null);
			}
			DBInstance found = instance.get();
			String status = found.dbInstanceStatus();
			if ("creating".equals(status)) {
				return DatabaseState.of(DatabaseState.Status.CREATING, null);
			}
			if ("deleting".equals(status)) {
				return DatabaseState.of(DatabaseState.Status.DELETING, null);
			}
			if (!SERVING.contains(status)) {
				return DatabaseState.of(DatabaseState.Status.FAILED, "the instance is " + status);
			}
			if (found.endpoint() == null || found.endpoint().address() == null) {
				return DatabaseState.of(DatabaseState.Status.CREATING, null);
			}
			String host = found.endpoint().address();
			int port = found.endpoint().port() == null ? PORT : found.endpoint().port();
			writeConnectionString(secretArn, spec, host, port);
			return DatabaseState.available(host + ":" + port, secretArn + ":" + URL_KEY + "::", clients);
		});
	}

	@Override
	public boolean deleteDatabase(DatabaseSpec spec, String finalSnapshotName) {
		if (finalSnapshotName == null || finalSnapshotName.isBlank()) {
			throw new IllegalArgumentException("a final snapshot name is required");
		}
		ProviderOperation operation = ProviderOperation.DELETE_DATABASE;
		return call(operation, () -> {
			Optional<DBInstance> instance = describeInstance(spec.resourceName());
			if (instance.isPresent()) {
				DBInstance found = instance.get();
				requireOwned(spec, rdsTags(found), operation, "RDS instance " + spec.resourceName());
				if ("deleting".equals(found.dbInstanceStatus())) {
					return false;
				}
				try {
					if (Boolean.TRUE.equals(found.deletionProtection())) {
						// The deletion was confirmed in the platform; a click in the console still has
						// to turn protection off by hand.
						rds.modifyDBInstance(ModifyDbInstanceRequest.builder()
								.dbInstanceIdentifier(spec.resourceName())
								.deletionProtection(false)
								.applyImmediately(true)
								.build());
						return false;
					}
					rds.deleteDBInstance(DeleteDbInstanceRequest.builder()
							.dbInstanceIdentifier(spec.resourceName())
							.skipFinalSnapshot(false)
							.finalDBSnapshotIdentifier(finalSnapshotName)
							.deleteAutomatedBackups(true)
							.build());
				} catch (InvalidDbInstanceStateException busy) {
					// Modifying or backing up: RDS accepts the deletion once that is over.
				}
				return false;
			}
			// The instance and its final snapshot are done; its network and credentials go next.
			if (!deleteSecurityGroup(spec, databaseGroupName(spec), operation)
					|| !deleteSecurityGroup(spec, clientsGroupName(spec), operation)) {
				return false;
			}
			scheduleSecretDeletion(spec, operation);
			return true;
		});
	}

	@Override
	public void close() {
		rds.close();
		ec2.close();
		secrets.close();
	}

	static String secretName(DatabaseSpec spec) {
		return "paas/" + spec.tenantId() + "/addons/" + spec.addonId();
	}

	static String databaseGroupName(DatabaseSpec spec) {
		return spec.resourceName() + "-db";
	}

	static String clientsGroupName(DatabaseSpec spec) {
		return spec.resourceName() + "-clients";
	}

	// --- Credentials -----------------------------------------------------------------------

	private String createCredentials(DatabaseSpec spec) {
		ObjectNode credentials = json.createObjectNode()
				.put("engine", "postgres")
				.put("username", MASTER_USERNAME)
				.put("password", password())
				.put("dbname", spec.databaseName())
				.put("port", PORT);
		try {
			return secrets.createSecret(CreateSecretRequest.builder()
					.name(secretName(spec))
					.description("Mini-PaaS credentials of add-on " + spec.name())
					.secretString(credentials.toString())
					.tags(secretTags(spec))
					.build()).arn();
		} catch (ResourceExistsException raced) {
			// Created by a reconciler whose lease expired mid-call: use that one.
			return ownedSecret(spec, describeSecret(secretName(spec)).orElseThrow(() -> raced),
					ProviderOperation.ENSURE_DATABASE);
		}
	}

	private String ownedSecret(DatabaseSpec spec, DescribeSecretResponse secret, ProviderOperation operation) {
		Map<String, String> tags = secret.tags() == null ? Map.of() : secret.tags().stream()
				.collect(Collectors.toMap(tag -> tag.key(), tag -> tag.value(), (first, second) -> first));
		requireOwned(spec, tags, operation, "Secret " + secretName(spec));
		if (secret.deletedDate() != null) {
			throw new ProviderFailure(operation, "Secret " + secretName(spec) + " is scheduled for deletion");
		}
		return secret.arn();
	}

	private JsonNode readCredentials(String secretArn) {
		String value = secrets.getSecretValue(GetSecretValueRequest.builder().secretId(secretArn).build()).secretString();
		try {
			JsonNode credentials = json.readTree(value);
			if (!credentials.hasNonNull("username") || !credentials.hasNonNull("password")) {
				throw new ProviderFailure(ProviderOperation.ENSURE_DATABASE, "the credentials secret is incomplete");
			}
			return credentials;
		} catch (JsonProcessingException exception) {
			// Never include the value in the message.
			throw new ProviderFailure(ProviderOperation.ENSURE_DATABASE, "the credentials secret is not JSON");
		}
	}

	/** Adds the host and the connection string to the secret, unless they are already there. */
	private void writeConnectionString(String secretArn, DatabaseSpec spec, String host, int port) {
		JsonNode current = readCredentials(secretArn);
		String url = "postgresql://" + current.get("username").asText() + ":" + current.get("password").asText()
				+ "@" + host + ":" + port + "/" + spec.databaseName() + "?sslmode=require";
		if (url.equals(current.path(URL_KEY).asText(null))) {
			return;
		}
		ObjectNode updated = ((ObjectNode) current.deepCopy())
				.put("dbname", spec.databaseName())
				.put("host", host)
				.put("port", port)
				.put(URL_KEY, url);
		secrets.putSecretValue(PutSecretValueRequest.builder()
				.secretId(secretArn)
				.secretString(updated.toString())
				.build());
	}

	private void scheduleSecretDeletion(DatabaseSpec spec, ProviderOperation operation) {
		Optional<DescribeSecretResponse> secret = describeSecret(secretName(spec));
		if (secret.isEmpty() || secret.get().deletedDate() != null) {
			return;
		}
		String arn = ownedSecret(spec, secret.get(), operation);
		secrets.deleteSecret(DeleteSecretRequest.builder().secretId(arn).recoveryWindowInDays(RECOVERY_WINDOW_DAYS).build());
	}

	private Optional<DescribeSecretResponse> describeSecret(String name) {
		try {
			return Optional.of(secrets.describeSecret(DescribeSecretRequest.builder().secretId(name).build()));
		} catch (ResourceNotFoundException notFound) {
			return Optional.empty();
		}
	}

	private String password() {
		StringBuilder password = new StringBuilder(32);
		for (int i = 0; i < 32; i++) {
			password.append(ALPHANUMERIC.charAt(random.nextInt(ALPHANUMERIC.length())));
		}
		return password.toString();
	}

	// --- Network ---------------------------------------------------------------------------

	private String ensureSecurityGroup(DatabaseSpec spec, String name, String description) {
		Optional<SecurityGroup> existing = describeSecurityGroup(name);
		if (existing.isPresent()) {
			requireOwned(spec, ec2Tags(existing.get()), ProviderOperation.ENSURE_DATABASE, "Security group " + name);
			return existing.get().groupId();
		}
		try {
			return ec2.createSecurityGroup(CreateSecurityGroupRequest.builder()
					.groupName(name)
					.description(description)
					.vpcId(settings.vpcId())
					.tagSpecifications(TagSpecification.builder()
							.resourceType(ResourceType.SECURITY_GROUP)
							.tags(ec2Tags(spec, name))
							.build())
					.build()).groupId();
		} catch (Ec2Exception exception) {
			if ("InvalidGroup.Duplicate".equals(errorCode(exception))) {
				return describeSecurityGroup(name).map(SecurityGroup::groupId).orElseThrow(() -> exception);
			}
			throw exception;
		}
	}

	private void ensureIngress(String databaseGroup, String clientsGroup) {
		SecurityGroup group = ec2.describeSecurityGroups(DescribeSecurityGroupsRequest.builder()
				.groupIds(databaseGroup).build()).securityGroups().get(0);
		boolean present = group.ipPermissions().stream().anyMatch(permission -> "tcp".equals(permission.ipProtocol())
				&& Integer.valueOf(PORT).equals(permission.fromPort()) && Integer.valueOf(PORT).equals(permission.toPort())
				&& permission.userIdGroupPairs().stream().anyMatch(pair -> clientsGroup.equals(pair.groupId())));
		if (present) {
			return;
		}
		try {
			ec2.authorizeSecurityGroupIngress(AuthorizeSecurityGroupIngressRequest.builder()
					.groupId(databaseGroup)
					.ipPermissions(IpPermission.builder()
							.ipProtocol("tcp")
							.fromPort(PORT)
							.toPort(PORT)
							.userIdGroupPairs(UserIdGroupPair.builder()
									.groupId(clientsGroup)
									.description("PostgreSQL from services that need the add-on")
									.build())
							.build())
					.build());
		} catch (Ec2Exception exception) {
			if (!"InvalidPermission.Duplicate".equals(errorCode(exception))) {
				throw exception;
			}
		}
	}

	/** @return true once the group is gone; false while something still uses it */
	private boolean deleteSecurityGroup(DatabaseSpec spec, String name, ProviderOperation operation) {
		Optional<SecurityGroup> existing = describeSecurityGroup(name);
		if (existing.isEmpty()) {
			return true;
		}
		requireOwned(spec, ec2Tags(existing.get()), operation, "Security group " + name);
		try {
			ec2.deleteSecurityGroup(DeleteSecurityGroupRequest.builder().groupId(existing.get().groupId()).build());
			return true;
		} catch (Ec2Exception exception) {
			String code = errorCode(exception);
			if ("DependencyViolation".equals(code)) {
				// Network interfaces of the deleted instance or tasks take a few minutes to go.
				return false;
			}
			if ("InvalidGroup.NotFound".equals(code)) {
				return true;
			}
			throw exception;
		}
	}

	private Optional<SecurityGroup> describeSecurityGroup(String name) {
		return ec2.describeSecurityGroups(DescribeSecurityGroupsRequest.builder()
						.filters(Filter.builder().name("group-name").values(name).build(),
								Filter.builder().name("vpc-id").values(settings.vpcId()).build())
						.build())
				.securityGroups().stream().findFirst();
	}

	// --- Instance --------------------------------------------------------------------------

	private void createInstance(DatabaseSpec spec, String securityGroup, JsonNode credentials) {
		try {
			rds.createDBInstance(CreateDbInstanceRequest.builder()
					.dbInstanceIdentifier(spec.resourceName())
					.engine("postgres")
					.engineVersion(settings.engineVersion())
					.dbInstanceClass(settings.instanceClass())
					.allocatedStorage(settings.storageGb())
					.storageType("gp3")
					.storageEncrypted(true)
					.masterUsername(credentials.get("username").asText())
					.masterUserPassword(credentials.get("password").asText())
					.dbName(spec.databaseName())
					.port(PORT)
					.dbSubnetGroupName(settings.subnetGroup())
					.vpcSecurityGroupIds(securityGroup)
					.publiclyAccessible(false)
					.multiAZ(false)
					.backupRetentionPeriod(settings.backupRetentionDays())
					.deletionProtection(true)
					.copyTagsToSnapshot(true)
					.autoMinorVersionUpgrade(true)
					.tags(rdsTags(spec))
					.build());
		} catch (DbInstanceAlreadyExistsException raced) {
			// Created by a reconciler whose lease expired mid-call; the next call finds it.
		}
	}

	private Optional<DBInstance> describeInstance(String identifier) {
		try {
			return rds.describeDBInstances(DescribeDbInstancesRequest.builder().dbInstanceIdentifier(identifier).build())
					.dbInstances().stream().findFirst();
		} catch (DbInstanceNotFoundException notFound) {
			return Optional.empty();
		}
	}

	// --- Tags and errors -------------------------------------------------------------------

	private static void requireOwned(DatabaseSpec spec, Map<String, String> tags, ProviderOperation operation,
			String what) {
		if (!MANAGED_BY.equals(tags.get(TAG_MANAGED_BY)) || !spec.addonId().toString().equals(tags.get(TAG_ADDON))) {
			throw new ProviderFailure(operation, what + " exists but is not managed by the platform for this add-on");
		}
	}

	private static Map<String, String> ownerTags(DatabaseSpec spec) {
		return Map.of(
				TAG_MANAGED_BY, MANAGED_BY,
				TAG_TENANT, spec.tenantId().toString(),
				TAG_APPLICATION, spec.applicationId().toString(),
				TAG_ADDON, spec.addonId().toString());
	}

	private static List<software.amazon.awssdk.services.rds.model.Tag> rdsTags(DatabaseSpec spec) {
		return ownerTags(spec).entrySet().stream()
				.map(tag -> software.amazon.awssdk.services.rds.model.Tag.builder().key(tag.getKey()).value(tag.getValue()).build())
				.toList();
	}

	private static Map<String, String> rdsTags(DBInstance instance) {
		return instance.tagList() == null ? Map.of() : instance.tagList().stream()
				.collect(Collectors.toMap(tag -> tag.key(), tag -> tag.value(), (first, second) -> first));
	}

	private static List<software.amazon.awssdk.services.ec2.model.Tag> ec2Tags(DatabaseSpec spec, String name) {
		List<software.amazon.awssdk.services.ec2.model.Tag> tags = new java.util.ArrayList<>(ownerTags(spec).entrySet()
				.stream()
				.map(tag -> software.amazon.awssdk.services.ec2.model.Tag.builder().key(tag.getKey()).value(tag.getValue()).build())
				.toList());
		tags.add(software.amazon.awssdk.services.ec2.model.Tag.builder().key("Name").value(name).build());
		return tags;
	}

	private static Map<String, String> ec2Tags(SecurityGroup group) {
		return group.tags() == null ? Map.of() : group.tags().stream()
				.collect(Collectors.toMap(tag -> tag.key(), tag -> tag.value(), (first, second) -> first));
	}

	private static List<software.amazon.awssdk.services.secretsmanager.model.Tag> secretTags(DatabaseSpec spec) {
		return ownerTags(spec).entrySet().stream()
				.map(tag -> software.amazon.awssdk.services.secretsmanager.model.Tag.builder()
						.key(tag.getKey()).value(tag.getValue()).build())
				.toList();
	}

	private static String errorCode(Ec2Exception exception) {
		return exception.awsErrorDetails() == null ? null : exception.awsErrorDetails().errorCode();
	}

	private static <T> T call(ProviderOperation operation, Supplier<T> action) {
		try {
			return action.get();
		} catch (SdkException exception) {
			throw new ProviderFailure(operation, AwsCalls.errorMessage(exception), exception);
		}
	}
}
