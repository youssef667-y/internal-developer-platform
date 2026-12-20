package com.example.minipaas.provider.ecs;

import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.SecretReference;
import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.ObservedState;
import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import com.example.minipaas.provider.RoutingRef;
import com.example.minipaas.provider.ServiceSpec;
import com.example.minipaas.provider.TaskDefinitionRef;
import com.example.minipaas.provider.aws.AwsCalls;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.EcsClientBuilder;
import software.amazon.awssdk.services.ecs.model.AssignPublicIp;
import software.amazon.awssdk.services.ecs.model.AwsVpcConfiguration;
import software.amazon.awssdk.services.ecs.model.ClientException;
import software.amazon.awssdk.services.ecs.model.Compatibility;
import software.amazon.awssdk.services.ecs.model.ContainerDefinition;
import software.amazon.awssdk.services.ecs.model.CreateServiceRequest;
import software.amazon.awssdk.services.ecs.model.DeleteServiceRequest;
import software.amazon.awssdk.services.ecs.model.Deployment;
import software.amazon.awssdk.services.ecs.model.DeploymentCircuitBreaker;
import software.amazon.awssdk.services.ecs.model.DeploymentConfiguration;
import software.amazon.awssdk.services.ecs.model.DeploymentRolloutState;
import software.amazon.awssdk.services.ecs.model.DescribeServicesRequest;
import software.amazon.awssdk.services.ecs.model.DescribeTaskDefinitionRequest;
import software.amazon.awssdk.services.ecs.model.DescribeTaskDefinitionResponse;
import software.amazon.awssdk.services.ecs.model.KeyValuePair;
import software.amazon.awssdk.services.ecs.model.DeregisterTaskDefinitionRequest;
import software.amazon.awssdk.services.ecs.model.LaunchType;
import software.amazon.awssdk.services.ecs.model.ListTaskDefinitionsRequest;
import software.amazon.awssdk.services.ecs.model.ListTaskDefinitionsResponse;
import software.amazon.awssdk.services.ecs.model.LoadBalancer;
import software.amazon.awssdk.services.ecs.model.LogConfiguration;
import software.amazon.awssdk.services.ecs.model.LogDriver;
import software.amazon.awssdk.services.ecs.model.NetworkConfiguration;
import software.amazon.awssdk.services.ecs.model.NetworkMode;
import software.amazon.awssdk.services.ecs.model.PortMapping;
import software.amazon.awssdk.services.ecs.model.PropagateTags;
import software.amazon.awssdk.services.ecs.model.RegisterTaskDefinitionRequest;
import software.amazon.awssdk.services.ecs.model.Secret;
import software.amazon.awssdk.services.ecs.model.Service;
import software.amazon.awssdk.services.ecs.model.ServiceEvent;
import software.amazon.awssdk.services.ecs.model.ServiceField;
import software.amazon.awssdk.services.ecs.model.SortOrder;
import software.amazon.awssdk.services.ecs.model.Tag;
import software.amazon.awssdk.services.ecs.model.TaskDefinition;
import software.amazon.awssdk.services.ecs.model.TaskDefinitionField;
import software.amazon.awssdk.services.ecs.model.TaskDefinitionStatus;
import software.amazon.awssdk.services.ecs.model.TransportProtocol;
import software.amazon.awssdk.services.ecs.model.UpdateServiceRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;

/**
 * Runs services as ECS Fargate services.
 *
 * <p>Every operation reads the current AWS state first and changes only what differs, so each
 * call is safe to repeat. Resources are named {@code paas-{tenantShort}-{serviceName}} and tagged
 * {@code managed-by=paas}, {@code tenant} and {@code service}; the provider refuses to touch a
 * resource with that name that another service owns.
 *
 * <p>Each service is reachable through the shared ALB by its host name (see {@link AlbRouter}).
 */
public class EcsComputeProvider implements ComputeProvider, AutoCloseable {

	static final String CONTAINER_NAME = "app";
	static final String TAG_MANAGED_BY = "managed-by";
	static final String TAG_TENANT = "tenant";
	static final String TAG_SERVICE = "service";
	static final String TAG_REVISION = "paas-revision";
	static final String MANAGED_BY = "paas";

	private static final String STATUS_ACTIVE = "ACTIVE";
	private static final String STATUS_DRAINING = "DRAINING";
	private static final String TASK_DEFINITION_NOT_FOUND = "Unable to describe task definition";
	private static final String DEPLOYMENT_PRIMARY = "PRIMARY";
	/** How many recent ECS revisions of a family are searched for a platform revision. */
	private static final int RECENT_TASK_DEFINITIONS = 20;
	private static final int MAX_MESSAGE_LENGTH = 500;
	private static final int HEALTH_CHECK_GRACE_PERIOD_SECONDS = 30;

	private final EcsClient ecs;
	private final ElasticLoadBalancingV2Client elb;
	private final AlbRouter router;
	private final EcsSettings settings;
	private final String region;

	/**
	 * Builds the AWS clients from the default credential chain (for example {@code AWS_PROFILE}).
	 */
	public EcsComputeProvider(EcsSettings settings) {
		this(buildEcsClient(settings), buildElbClient(settings), settings);
	}

	public EcsComputeProvider(EcsClient ecs, ElasticLoadBalancingV2Client elb, EcsSettings settings) {
		this.ecs = ecs;
		this.elb = elb;
		this.router = new AlbRouter(elb, settings);
		this.settings = settings;
		this.region = settings.hasRegion() ? settings.region() : ecs.serviceClientConfiguration().region().id();
	}

	@Override
	public TaskDefinitionRef ensureTaskDefinition(ServiceSpec spec, Revision revision) {
		ProviderOperation operation = ProviderOperation.ENSURE_TASK_DEFINITION;
		String family = resourceName(spec);
		return call(operation, () -> {
			// Registering creates a new ECS revision on every call, so reuse one registered for this
			// platform revision: usually the latest, or an older one, such as the revision that
			// keeps serving after a failed deployment.
			Optional<DescribeTaskDefinitionResponse> latest = describeTaskDefinition(family);
			if (latest.isPresent()) {
				Map<String, String> tags = tagMap(latest.get().tags());
				if (!MANAGED_BY.equals(tags.get(TAG_MANAGED_BY))) {
					throw new ProviderFailure(operation,
							"Task definition family " + family + " exists but is not managed by the platform");
				}
				if (registeredFor(spec, revision, tags)) {
					return toRef(latest.get().taskDefinition(), spec);
				}
				Optional<TaskDefinitionRef> older = findRegistered(
						family, spec, revision, latest.get().taskDefinition().taskDefinitionArn());
				if (older.isPresent()) {
					return older.get();
				}
			}
			TaskDefinition registered = ecs.registerTaskDefinition(taskDefinitionRequest(family, spec, revision))
					.taskDefinition();
			return toRef(registered, spec);
		});
	}

	@Override
	public RoutingRef ensureRouting(ServiceSpec spec) {
		return call(ProviderOperation.ENSURE_ROUTING, () -> router.ensure(spec));
	}

	@Override
	public void ensureService(ServiceSpec spec, TaskDefinitionRef taskDefinition, RoutingRef routing, int replicas) {
		if (replicas < 1) {
			throw new IllegalArgumentException("replicas must be positive");
		}
		if (!spec.serviceId().equals(taskDefinition.serviceId()) || !spec.serviceId().equals(routing.serviceId())) {
			throw new IllegalArgumentException("provider references must belong to the service");
		}

		ProviderOperation operation = ProviderOperation.ENSURE_SERVICE;
		String name = resourceName(spec);
		String taskDefinitionId = taskDefinition.family() + ":" + taskDefinition.revision();
		List<LoadBalancer> loadBalancers = loadBalancers(spec, routing);
		run(operation, () -> {
			Optional<Service> existing = describeService(name);
			if (existing.isEmpty() || !isLive(existing.get())) {
				ecs.createService(createServiceRequest(name, spec, taskDefinitionId, replicas, loadBalancers));
				return;
			}

			Service current = existing.get();
			if (STATUS_DRAINING.equals(current.status())) {
				// A deleted service (by hand, or an earlier service of the same name) drains for a
				// few minutes before the name can be used again. Waiting is not an error: observe
				// reports the service as absent, and the reconciler looks again shortly.
				return;
			}
			requireOwnedBy(spec, tagMap(current.tags()), operation, "ECS service " + name);
			boolean sameTaskDefinition = current.taskDefinition() != null
					&& current.taskDefinition().endsWith("/" + taskDefinitionId);
			boolean sameLoadBalancers = loadBalancerKeys(current.loadBalancers()).equals(loadBalancerKeys(loadBalancers));
			Set<String> currentGroups = currentSecurityGroups(current);
			boolean sameSecurityGroups = currentGroups == null || currentGroups.equals(Set.copyOf(securityGroups(spec)));
			if (!sameTaskDefinition || current.desiredCount() != replicas || !sameLoadBalancers || !sameSecurityGroups) {
				UpdateServiceRequest.Builder update = UpdateServiceRequest.builder()
						.cluster(settings.cluster())
						.service(name)
						.taskDefinition(taskDefinitionId)
						.desiredCount(replicas);
				if (!sameSecurityGroups) {
					// Part of the same deployment as the task definition, so the circuit breaker
					// rolls both back together.
					update.networkConfiguration(networkConfiguration(spec));
				}
				if (!sameLoadBalancers) {
					// Attaches (or moves) the target group on a running service.
					update.loadBalancers(loadBalancers);
					if (!loadBalancers.isEmpty()) {
						update.healthCheckGracePeriodSeconds(HEALTH_CHECK_GRACE_PERIOD_SECONDS);
					}
				}
				ecs.updateService(update.build());
			}
		});
	}

	@Override
	public ObservedState observe(ServiceSpec spec, TaskDefinitionRef expected) {
		ProviderOperation operation = ProviderOperation.OBSERVE;
		String name = resourceName(spec);
		return call(operation, () -> {
			Optional<Service> existing = describeService(name);
			if (existing.isEmpty() || !STATUS_ACTIVE.equals(existing.get().status())) {
				return ObservedState.absent(spec.serviceId());
			}

			Service current = existing.get();
			requireOwnedBy(spec, tagMap(current.tags()), operation, "ECS service " + name);
			String expectedSuffix = "/" + expected.family() + ":" + expected.revision();
			TaskDefinitionRef running = parseTaskDefinition(current.taskDefinition(), spec);
			int desired = current.desiredCount();
			int runningCount = current.runningCount();

			// With rollback enabled, a tripped circuit breaker leaves the failed deployment in the
			// list for a while, next to a new primary deployment of the previous task definition.
			Optional<Deployment> failed = current.deployments().stream()
					.filter(deployment -> deployment.rolloutState() == DeploymentRolloutState.FAILED)
					.filter(deployment -> deployment.taskDefinition() != null
							&& deployment.taskDefinition().endsWith(expectedSuffix))
					.findFirst();
			if (failed.isPresent()) {
				return new ObservedState(spec.serviceId(), ObservedState.Rollout.FAILED,
						truncate(failed.get().rolloutStateReason()), desired, runningCount, running);
			}
			if (current.taskDefinition() == null || !current.taskDefinition().endsWith(expectedSuffix)) {
				// Either nobody deployed the expected task definition yet, or ECS rolled it back
				// and the failed deployment is gone; the service events still say why.
				String message = latestFailureEvent(current)
						.orElse("ECS service runs " + (running == null ? "no task definition" : running.family() + ":" + running.revision()));
				return new ObservedState(spec.serviceId(), ObservedState.Rollout.OTHER_REVISION,
						truncate(message), desired, runningCount, running);
			}

			Deployment primary = current.deployments().stream()
					.filter(deployment -> DEPLOYMENT_PRIMARY.equals(deployment.status()))
					.findFirst()
					.orElse(null);
			if (primary != null && primary.rolloutState() == DeploymentRolloutState.COMPLETED) {
				return new ObservedState(spec.serviceId(), ObservedState.Rollout.COMPLETED, null,
						desired, runningCount, running);
			}
			return new ObservedState(spec.serviceId(), ObservedState.Rollout.IN_PROGRESS,
					primary == null ? null : truncate(primary.rolloutStateReason()), desired, runningCount, running);
		});
	}

	/**
	 * Tears the service down in reverse order of creation, one step per call while AWS works:
	 * <ol>
	 *   <li>delete the ECS service, which stops its tasks, and wait while it drains;</li>
	 *   <li>delete the listener rule and the target group (refused while still in use);</li>
	 *   <li>deregister the service's task definitions.</li>
	 * </ol>
	 */
	@Override
	public boolean deleteService(ServiceSpec spec) {
		ProviderOperation operation = ProviderOperation.DELETE_SERVICE;
		String name = resourceName(spec);
		return call(operation, () -> {
			Optional<Service> existing = describeService(name);
			if (existing.isPresent() && STATUS_ACTIVE.equals(existing.get().status())) {
				requireOwnedBy(spec, tagMap(existing.get().tags()), operation, "ECS service " + name);
				ecs.deleteService(DeleteServiceRequest.builder()
						.cluster(settings.cluster())
						.service(name)
						.force(true)
						.build());
				return false;
			}
			if (existing.isPresent() && STATUS_DRAINING.equals(existing.get().status())) {
				return false;
			}
			if (!router.delete(spec)) {
				return false;
			}
			deregisterTaskDefinitions(resourceName(spec), spec);
			return true;
		});
	}

	@Override
	public void close() {
		ecs.close();
		elb.close();
	}

	static String resourceName(ServiceSpec spec) {
		return "paas-" + spec.tenantId().toString().substring(0, 8) + "-" + spec.name();
	}

	/**
	 * Searches the family's recent ACTIVE revisions, newest first, for one registered for
	 * {@code revision}.
	 */
	private Optional<TaskDefinitionRef> findRegistered(
			String family, ServiceSpec spec, Revision revision, String alreadyChecked) {
		List<String> arns = ecs.listTaskDefinitions(ListTaskDefinitionsRequest.builder()
						.familyPrefix(family)
						.status(TaskDefinitionStatus.ACTIVE)
						.sort(SortOrder.DESC)
						.maxResults(RECENT_TASK_DEFINITIONS)
						.build())
				.taskDefinitionArns();
		for (String arn : arns) {
			if (arn.equals(alreadyChecked) || !arn.contains("/" + family + ":")) {
				continue;
			}
			Optional<DescribeTaskDefinitionResponse> described = describeTaskDefinition(arn);
			if (described.isPresent() && registeredFor(spec, revision, tagMap(described.get().tags()))) {
				return Optional.of(toRef(described.get().taskDefinition(), spec));
			}
		}
		return Optional.empty();
	}

	private static boolean registeredFor(ServiceSpec spec, Revision revision, Map<String, String> tags) {
		return MANAGED_BY.equals(tags.get(TAG_MANAGED_BY))
				&& spec.serviceId().toString().equals(tags.get(TAG_SERVICE))
				&& revision.getId().toString().equals(tags.get(TAG_REVISION));
	}

	/**
	 * Deregisters the family's ACTIVE revisions that belong to this service. Revisions tagged for
	 * another service, such as an earlier service with the same name, are left alone.
	 */
	private void deregisterTaskDefinitions(String family, ServiceSpec spec) {
		String nextToken = null;
		List<String> owned = new ArrayList<>();
		do {
			ListTaskDefinitionsResponse page = ecs.listTaskDefinitions(ListTaskDefinitionsRequest.builder()
					.familyPrefix(family)
					.status(TaskDefinitionStatus.ACTIVE)
					.nextToken(nextToken)
					.build());
			for (String arn : page.taskDefinitionArns()) {
				if (!arn.contains("/" + family + ":")) {
					continue;
				}
				Optional<DescribeTaskDefinitionResponse> described = describeTaskDefinition(arn);
				Map<String, String> tags = described.map(response -> tagMap(response.tags())).orElse(Map.of());
				if (MANAGED_BY.equals(tags.get(TAG_MANAGED_BY))
						&& spec.serviceId().toString().equals(tags.get(TAG_SERVICE))) {
					owned.add(arn);
				}
			}
			nextToken = page.nextToken();
		} while (nextToken != null);
		for (String arn : owned) {
			ecs.deregisterTaskDefinition(DeregisterTaskDefinitionRequest.builder().taskDefinition(arn).build());
		}
	}

	private static Optional<String> latestFailureEvent(Service service) {
		// Events are newest first.
		return service.events().stream()
				.map(ServiceEvent::message)
				.filter(message -> message != null && message.contains("deployment failed"))
				.findFirst();
	}

	private static String truncate(String message) {
		if (message == null || message.length() <= MAX_MESSAGE_LENGTH) {
			return message;
		}
		return message.substring(0, MAX_MESSAGE_LENGTH);
	}

	/**
	 * Describes the family's latest ACTIVE revision, or the given {@code family:revision} or ARN.
	 */
	private Optional<DescribeTaskDefinitionResponse> describeTaskDefinition(String family) {
		try {
			return Optional.of(ecs.describeTaskDefinition(DescribeTaskDefinitionRequest.builder()
					.taskDefinition(family)
					.include(TaskDefinitionField.TAGS)
					.build()));
		} catch (ClientException exception) {
			if (errorMessage(exception).contains(TASK_DEFINITION_NOT_FOUND)) {
				return Optional.empty();
			}
			throw exception;
		}
	}

	private Optional<Service> describeService(String name) {
		return ecs.describeServices(DescribeServicesRequest.builder()
						.cluster(settings.cluster())
						.services(name)
						.include(ServiceField.TAGS)
						.build())
				.services()
				.stream()
				.findFirst();
	}

	/**
	 * A service is live while ACTIVE or DRAINING. Once INACTIVE its name can be used again.
	 */
	private static boolean isLive(Service service) {
		return STATUS_ACTIVE.equals(service.status()) || STATUS_DRAINING.equals(service.status());
	}

	private RegisterTaskDefinitionRequest taskDefinitionRequest(String family, ServiceSpec spec, Revision revision) {
		List<KeyValuePair> environment = new TreeMap<>(revision.getEnv()).entrySet().stream()
				.map(entry -> KeyValuePair.builder().name(entry.getKey()).value(entry.getValue()).build())
				.toList();
		// ECS fetches each secret when a task starts, using the execution role. Pinning the version
		// keeps a revision's secrets fixed: later changes make a new revision instead.
		List<Secret> secrets = new ArrayList<>(new TreeMap<>(revision.getSecrets()).entrySet().stream()
				.map(entry -> Secret.builder()
						.name(entry.getKey())
						.valueFrom(secretValueFrom(entry.getValue()))
						.build())
				.toList());
		// Add-on connection strings (ADR 0021): not pinned, so that new tasks get rotated credentials.
		spec.addons().forEach(addon -> secrets.add(Secret.builder()
				.name(addon.envName())
				.valueFrom(addon.connectionSecretRef())
				.build()));
		ContainerDefinition container = ContainerDefinition.builder()
				.name(CONTAINER_NAME)
				.image(revision.getImage())
				.essential(true)
				.portMappings(PortMapping.builder()
						.containerPort(revision.getPort())
						.protocol(TransportProtocol.TCP)
						.build())
				.environment(environment)
				.secrets(secrets)
				.logConfiguration(LogConfiguration.builder()
						.logDriver(LogDriver.AWSLOGS)
						.options(Map.of(
								"awslogs-group", settings.logGroup(),
								"awslogs-region", region,
								"awslogs-stream-prefix", family))
						.build())
				.build();

		List<Tag> tags = new ArrayList<>(ownerTags(spec));
		tags.add(tag(TAG_REVISION, revision.getId().toString()));
		return RegisterTaskDefinitionRequest.builder()
				.family(family)
				.networkMode(NetworkMode.AWSVPC)
				.requiresCompatibilities(Compatibility.FARGATE)
				.cpu(String.valueOf(revision.getCpu()))
				.memory(String.valueOf(revision.getMemory()))
				.executionRoleArn(settings.executionRoleArn())
				.containerDefinitions(container)
				.tags(tags)
				.build();
	}

	private static List<LoadBalancer> loadBalancers(ServiceSpec spec, RoutingRef routing) {
		if (!routing.routed()) {
			return List.of();
		}
		return List.of(LoadBalancer.builder()
				.targetGroupArn(routing.targetGroupArn())
				.containerName(CONTAINER_NAME)
				.containerPort(spec.port())
				.build());
	}

	private static Set<String> loadBalancerKeys(List<LoadBalancer> loadBalancers) {
		return loadBalancers.stream()
				.map(lb -> lb.targetGroupArn() + "|" + lb.containerName() + "|" + lb.containerPort())
				.collect(Collectors.toSet());
	}

	private CreateServiceRequest createServiceRequest(
			String name, ServiceSpec spec, String taskDefinitionId, int replicas, List<LoadBalancer> loadBalancers) {
		CreateServiceRequest.Builder request = CreateServiceRequest.builder()
				.cluster(settings.cluster())
				.serviceName(name)
				.taskDefinition(taskDefinitionId)
				.desiredCount(replicas)
				.launchType(LaunchType.FARGATE)
				.networkConfiguration(networkConfiguration(spec))
				.deploymentConfiguration(DeploymentConfiguration.builder()
						// The circuit breaker stops a failing rollout and rolls back to the last
						// working task definition, so the previous revision keeps serving.
						.deploymentCircuitBreaker(DeploymentCircuitBreaker.builder().enable(true).rollback(true).build())
						.minimumHealthyPercent(100)
						.maximumPercent(200)
						.build())
				.enableECSManagedTags(true)
				.propagateTags(PropagateTags.SERVICE)
				.tags(ownerTags(spec))
				.loadBalancers(loadBalancers);
		if (!loadBalancers.isEmpty()) {
			request.healthCheckGracePeriodSeconds(HEALTH_CHECK_GRACE_PERIOD_SECONDS);
		}
		return request.build();
	}

	private NetworkConfiguration networkConfiguration(ServiceSpec spec) {
		return NetworkConfiguration.builder()
				.awsvpcConfiguration(AwsVpcConfiguration.builder()
						.subnets(settings.subnets())
						.securityGroups(securityGroups(spec))
						.assignPublicIp(settings.assignPublicIp() ? AssignPublicIp.ENABLED : AssignPublicIp.DISABLED)
						.build())
				.build();
	}

	/**
	 * The platform's task security groups, plus the "clients" group of each add-on the revision
	 * needs: only tasks carrying it can reach that database (ADR 0021).
	 */
	List<String> securityGroups(ServiceSpec spec) {
		List<String> groups = new ArrayList<>(settings.securityGroups());
		spec.addons().stream()
				.map(addon -> addon.clientSecurityGroupRef())
				.filter(group -> !groups.contains(group))
				.sorted()
				.forEach(groups::add);
		return groups;
	}

	/** The service's security groups, or null if ECS did not report a network configuration. */
	private static Set<String> currentSecurityGroups(Service service) {
		if (service.networkConfiguration() == null || service.networkConfiguration().awsvpcConfiguration() == null) {
			return null;
		}
		return Set.copyOf(service.networkConfiguration().awsvpcConfiguration().securityGroups());
	}

	private static List<Tag> ownerTags(ServiceSpec spec) {
		return List.of(
				tag(TAG_MANAGED_BY, MANAGED_BY),
				tag(TAG_TENANT, spec.tenantId().toString()),
				tag(TAG_SERVICE, spec.serviceId().toString()));
	}

	private static Tag tag(String key, String value) {
		return Tag.builder().key(key).value(value).build();
	}

	private static Map<String, String> tagMap(List<Tag> tags) {
		return tags.stream().collect(Collectors.toMap(Tag::key, Tag::value, (first, second) -> second));
	}

	private static void requireOwnedBy(
			ServiceSpec spec, Map<String, String> tags, ProviderOperation operation, String resource) {
		if (!MANAGED_BY.equals(tags.get(TAG_MANAGED_BY))
				|| !spec.serviceId().toString().equals(tags.get(TAG_SERVICE))) {
			throw new ProviderFailure(operation,
					resource + " exists but is not managed by the platform for service " + spec.serviceId());
		}
	}

	private static TaskDefinitionRef toRef(TaskDefinition taskDefinition, ServiceSpec spec) {
		return new TaskDefinitionRef(
				taskDefinition.family(), String.valueOf(taskDefinition.revision()), spec.serviceId());
	}

	/**
	 * Parses {@code arn:aws:ecs:region:account:task-definition/family:revision}.
	 */
	private static TaskDefinitionRef parseTaskDefinition(String arn, ServiceSpec spec) {
		if (arn == null) {
			return null;
		}
		String familyAndRevision = arn.substring(arn.lastIndexOf('/') + 1);
		int separator = familyAndRevision.lastIndexOf(':');
		return new TaskDefinitionRef(
				familyAndRevision.substring(0, separator), familyAndRevision.substring(separator + 1), spec.serviceId());
	}

	private <T> T call(ProviderOperation operation, Supplier<T> action) {
		try {
			return action.get();
		} catch (SdkException exception) {
			throw new ProviderFailure(operation, errorMessage(exception), exception);
		}
	}

	private void run(ProviderOperation operation, Runnable action) {
		call(operation, () -> {
			action.run();
			return null;
		});
	}

	/**
	 * {@code <secret ARN>:<json key>:<version stage>:<version id>}, with the key and stage left
	 * empty: the whole secret string, at exactly the pinned version.
	 */
	static String secretValueFrom(SecretReference reference) {
		return reference.arn() + ":::" + reference.versionId();
	}

	private static String errorMessage(SdkException exception) {
		return AwsCalls.errorMessage(exception);
	}

	private static void configureCalls(ClientOverrideConfiguration.Builder configuration) {
		AwsCalls.configure(configuration);
	}

	private static EcsClient buildEcsClient(EcsSettings settings) {
		EcsClientBuilder builder = EcsClient.builder()
				.overrideConfiguration(EcsComputeProvider::configureCalls);
		if (settings.hasRegion()) {
			builder.region(Region.of(settings.region()));
		}
		return builder.build();
	}

	private static ElasticLoadBalancingV2Client buildElbClient(EcsSettings settings) {
		var builder = ElasticLoadBalancingV2Client.builder()
				.overrideConfiguration(EcsComputeProvider::configureCalls);
		if (settings.hasRegion()) {
			builder.region(Region.of(settings.region()));
		}
		return builder.build();
	}
}
