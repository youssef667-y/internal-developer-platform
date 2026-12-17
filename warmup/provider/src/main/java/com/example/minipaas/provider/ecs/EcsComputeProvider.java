package com.example.minipaas.provider.ecs;

import com.example.minipaas.domain.Revision;
import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.ObservedState;
import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import com.example.minipaas.provider.RoutingRef;
import com.example.minipaas.provider.ServiceSpec;
import com.example.minipaas.provider.TaskDefinitionRef;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.retry.RetryMode;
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
import software.amazon.awssdk.services.ecs.model.LaunchType;
import software.amazon.awssdk.services.ecs.model.LogConfiguration;
import software.amazon.awssdk.services.ecs.model.LogDriver;
import software.amazon.awssdk.services.ecs.model.NetworkConfiguration;
import software.amazon.awssdk.services.ecs.model.NetworkMode;
import software.amazon.awssdk.services.ecs.model.PortMapping;
import software.amazon.awssdk.services.ecs.model.PropagateTags;
import software.amazon.awssdk.services.ecs.model.RegisterTaskDefinitionRequest;
import software.amazon.awssdk.services.ecs.model.Service;
import software.amazon.awssdk.services.ecs.model.ServiceField;
import software.amazon.awssdk.services.ecs.model.Tag;
import software.amazon.awssdk.services.ecs.model.TaskDefinition;
import software.amazon.awssdk.services.ecs.model.TaskDefinitionField;
import software.amazon.awssdk.services.ecs.model.TransportProtocol;
import software.amazon.awssdk.services.ecs.model.UpdateServiceRequest;

/**
 * Runs services as ECS Fargate services.
 *
 * <p>Every operation reads the current AWS state first and changes only what differs, so each
 * call is safe to repeat. Resources are named {@code paas-{tenantShort}-{serviceName}} and tagged
 * {@code managed-by=paas}, {@code tenant} and {@code service}; the provider refuses to touch a
 * resource with that name that another service owns.
 *
 * <p>Phase 1 scope: task definitions, ECS services, observation and a forced delete. Load balancer
 * routing arrives on Day 6; until then services run without a load balancer.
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

	private final EcsClient ecs;
	private final EcsSettings settings;
	private final String region;

	/**
	 * Builds an ECS client from the default credential chain (for example {@code AWS_PROFILE}).
	 */
	public EcsComputeProvider(EcsSettings settings) {
		this(buildClient(settings), settings);
	}

	public EcsComputeProvider(EcsClient ecs, EcsSettings settings) {
		this.ecs = ecs;
		this.settings = settings;
		this.region = settings.hasRegion() ? settings.region() : ecs.serviceClientConfiguration().region().id();
	}

	@Override
	public TaskDefinitionRef ensureTaskDefinition(ServiceSpec spec, Revision revision) {
		ProviderOperation operation = ProviderOperation.ENSURE_TASK_DEFINITION;
		String family = resourceName(spec);
		return call(operation, () -> {
			Optional<DescribeTaskDefinitionResponse> latest = describeLatestTaskDefinition(family);
			if (latest.isPresent()) {
				Map<String, String> tags = tagMap(latest.get().tags());
				requireOwnedBy(spec, tags, operation, "Task definition family " + family);
				// Registering creates a new ECS revision on every call, so reuse the latest one
				// when it was registered for this platform revision.
				if (revision.getId().toString().equals(tags.get(TAG_REVISION))) {
					return toRef(latest.get().taskDefinition(), spec);
				}
			}
			TaskDefinition registered = ecs.registerTaskDefinition(taskDefinitionRequest(family, spec, revision))
					.taskDefinition();
			return toRef(registered, spec);
		});
	}

	/**
	 * Day 5: services are not yet behind the load balancer.
	 */
	@Override
	public RoutingRef ensureRouting(ServiceSpec spec) {
		return RoutingRef.unrouted(spec.serviceId());
	}

	@Override
	public void ensureService(ServiceSpec spec, TaskDefinitionRef taskDefinition, RoutingRef routing, int replicas) {
		if (replicas < 1) {
			throw new IllegalArgumentException("replicas must be positive");
		}
		if (!spec.serviceId().equals(taskDefinition.serviceId()) || !spec.serviceId().equals(routing.serviceId())) {
			throw new IllegalArgumentException("provider references must belong to the service");
		}
		if (routing.routed()) {
			throw new IllegalArgumentException("load balancer routing is not supported until Day 6");
		}

		ProviderOperation operation = ProviderOperation.ENSURE_SERVICE;
		String name = resourceName(spec);
		String taskDefinitionId = taskDefinition.family() + ":" + taskDefinition.revision();
		run(operation, () -> {
			Optional<Service> existing = describeService(name);
			if (existing.isEmpty() || !isLive(existing.get())) {
				ecs.createService(createServiceRequest(name, spec, taskDefinitionId, replicas));
				return;
			}

			Service current = existing.get();
			requireOwnedBy(spec, tagMap(current.tags()), operation, "ECS service " + name);
			if (STATUS_DRAINING.equals(current.status())) {
				throw new ProviderFailure(operation, "ECS service " + name + " is still being deleted");
			}
			boolean sameTaskDefinition = current.taskDefinition() != null
					&& current.taskDefinition().endsWith("/" + taskDefinitionId);
			if (!sameTaskDefinition || current.desiredCount() != replicas) {
				ecs.updateService(UpdateServiceRequest.builder()
						.cluster(settings.cluster())
						.service(name)
						.taskDefinition(taskDefinitionId)
						.desiredCount(replicas)
						.build());
			}
		});
	}

	@Override
	public ObservedState observe(ServiceSpec spec) {
		ProviderOperation operation = ProviderOperation.OBSERVE;
		String name = resourceName(spec);
		return call(operation, () -> {
			Optional<Service> existing = describeService(name);
			if (existing.isEmpty() || !STATUS_ACTIVE.equals(existing.get().status())) {
				return ObservedState.absent(spec.serviceId());
			}

			Service current = existing.get();
			requireOwnedBy(spec, tagMap(current.tags()), operation, "ECS service " + name);
			Deployment primary = current.deployments().stream()
					.filter(deployment -> "PRIMARY".equals(deployment.status()))
					.findFirst()
					.orElse(null);
			boolean rolloutCompleted = primary != null && primary.rolloutState() == DeploymentRolloutState.COMPLETED;
			return new ObservedState(
					spec.serviceId(),
					true,
					rolloutCompleted,
					current.desiredCount(),
					current.runningCount(),
					parseTaskDefinition(current.taskDefinition(), spec),
					RoutingRef.unrouted(spec.serviceId()));
		});
	}

	/**
	 * Deletes the ECS service, stopping its tasks. Deregistering task definitions and waiting for
	 * the service to drain belong to the Day 8 teardown.
	 */
	@Override
	public void deleteService(ServiceSpec spec) {
		ProviderOperation operation = ProviderOperation.DELETE_SERVICE;
		String name = resourceName(spec);
		run(operation, () -> {
			Optional<Service> existing = describeService(name);
			if (existing.isEmpty() || !STATUS_ACTIVE.equals(existing.get().status())) {
				return;
			}
			requireOwnedBy(spec, tagMap(existing.get().tags()), operation, "ECS service " + name);
			ecs.deleteService(DeleteServiceRequest.builder()
					.cluster(settings.cluster())
					.service(name)
					.force(true)
					.build());
		});
	}

	@Override
	public void close() {
		ecs.close();
	}

	static String resourceName(ServiceSpec spec) {
		return "paas-" + spec.tenantId().toString().substring(0, 8) + "-" + spec.name();
	}

	private Optional<DescribeTaskDefinitionResponse> describeLatestTaskDefinition(String family) {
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
		ContainerDefinition container = ContainerDefinition.builder()
				.name(CONTAINER_NAME)
				.image(revision.getImage())
				.essential(true)
				.portMappings(PortMapping.builder()
						.containerPort(revision.getPort())
						.protocol(TransportProtocol.TCP)
						.build())
				.environment(environment)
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

	private CreateServiceRequest createServiceRequest(
			String name, ServiceSpec spec, String taskDefinitionId, int replicas) {
		return CreateServiceRequest.builder()
				.cluster(settings.cluster())
				.serviceName(name)
				.taskDefinition(taskDefinitionId)
				.desiredCount(replicas)
				.launchType(LaunchType.FARGATE)
				.networkConfiguration(NetworkConfiguration.builder()
						.awsvpcConfiguration(AwsVpcConfiguration.builder()
								.subnets(settings.subnets())
								.securityGroups(settings.securityGroups())
								.assignPublicIp(settings.assignPublicIp() ? AssignPublicIp.ENABLED : AssignPublicIp.DISABLED)
								.build())
						.build())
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
				.build();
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

	private static String errorMessage(SdkException exception) {
		if (exception instanceof AwsServiceException serviceException) {
			AwsErrorDetails details = serviceException.awsErrorDetails();
			if (details != null && details.errorMessage() != null) {
				return details.errorCode() == null
						? details.errorMessage()
						: details.errorCode() + ": " + details.errorMessage();
			}
		}
		return exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
	}

	private static EcsClient buildClient(EcsSettings settings) {
		EcsClientBuilder builder = EcsClient.builder()
				// Standard mode retries throttling and transient errors with jittered backoff.
				.overrideConfiguration(configuration -> configuration.retryStrategy(RetryMode.STANDARD));
		if (settings.hasRegion()) {
			builder.region(Region.of(settings.region()));
		}
		return builder.build();
	}
}
