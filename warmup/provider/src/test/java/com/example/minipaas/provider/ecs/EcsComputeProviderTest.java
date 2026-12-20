package com.example.minipaas.provider.ecs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.SecretReference;
import com.example.minipaas.provider.ObservedState;
import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.RoutingRef;
import com.example.minipaas.provider.ServiceSpec;
import com.example.minipaas.provider.TaskDefinitionRef;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import com.example.minipaas.provider.AddonBinding;
import software.amazon.awssdk.services.ecs.model.AwsVpcConfiguration;
import software.amazon.awssdk.services.ecs.model.NetworkConfiguration;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.AssignPublicIp;
import software.amazon.awssdk.services.ecs.model.ClientException;
import software.amazon.awssdk.services.ecs.model.Compatibility;
import software.amazon.awssdk.services.ecs.model.ContainerDefinition;
import software.amazon.awssdk.services.ecs.model.CreateServiceRequest;
import software.amazon.awssdk.services.ecs.model.DeleteServiceRequest;
import software.amazon.awssdk.services.ecs.model.Deployment;
import software.amazon.awssdk.services.ecs.model.DeploymentRolloutState;
import software.amazon.awssdk.services.ecs.model.DescribeServicesRequest;
import software.amazon.awssdk.services.ecs.model.DescribeServicesResponse;
import software.amazon.awssdk.services.ecs.model.DescribeTaskDefinitionRequest;
import software.amazon.awssdk.services.ecs.model.DescribeTaskDefinitionResponse;
import software.amazon.awssdk.services.ecs.model.EcsException;
import software.amazon.awssdk.services.ecs.model.Failure;
import software.amazon.awssdk.services.ecs.model.KeyValuePair;
import software.amazon.awssdk.services.ecs.model.LaunchType;
import software.amazon.awssdk.services.ecs.model.NetworkMode;
import software.amazon.awssdk.services.ecs.model.PropagateTags;
import software.amazon.awssdk.services.ecs.model.RegisterTaskDefinitionRequest;
import software.amazon.awssdk.services.ecs.model.RegisterTaskDefinitionResponse;
import software.amazon.awssdk.services.ecs.model.Service;
import software.amazon.awssdk.services.ecs.model.Tag;
import software.amazon.awssdk.services.ecs.model.TaskDefinition;
import software.amazon.awssdk.services.ecs.model.UpdateServiceRequest;
import software.amazon.awssdk.services.ecs.model.DeregisterTaskDefinitionRequest;
import software.amazon.awssdk.services.ecs.model.ListTaskDefinitionsRequest;
import software.amazon.awssdk.services.ecs.model.ListTaskDefinitionsResponse;
import software.amazon.awssdk.services.ecs.model.ServiceEvent;
import com.example.minipaas.provider.ObservedState.Rollout;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeTagsRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeTagsResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeTargetGroupsResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ResourceInUseException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TagDescription;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroup;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DeleteRuleRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DeleteTargetGroupRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeRulesRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeRulesResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeTargetGroupsRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroupNotFoundException;

class EcsComputeProviderTest {

	private static final UUID TENANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
	private static final String FAMILY = "paas-00000000-demo";
	private static final String TASK_DEFINITION_ARN_PREFIX =
			"arn:aws:ecs:eu-north-1:000000000000:task-definition/" + FAMILY + ":";
	private static final EcsSettings SETTINGS = new EcsSettings(
			"eu-north-1",
			"mini-paas-dev",
			List.of("subnet-a", "subnet-b"),
			List.of("sg-tasks"),
			"arn:aws:iam::000000000000:role/mini-paas-dev-ecs-execution",
			"/mini-paas-dev/services",
			true,
			"vpc-1",
			"arn:aws:elasticloadbalancing:eu-north-1:000000000000:listener/app/mini-paas-dev/1/2",
			null);
	private static final String TARGET_GROUP_ARN =
			"arn:aws:elasticloadbalancing:eu-north-1:000000000000:targetgroup/paas-abc/1";

	private EcsClient ecs;
	private ElasticLoadBalancingV2Client elb;
	private EcsComputeProvider provider;
	private Revision revision;
	private ServiceSpec spec;

	@BeforeEach
	void setUp() {
		ecs = mock(EcsClient.class);
		elb = mock(ElasticLoadBalancingV2Client.class);
		when(elb.describeRules(any(DescribeRulesRequest.class))).thenReturn(DescribeRulesResponse.builder().build());
		when(elb.describeTargetGroups(any(DescribeTargetGroupsRequest.class)))
				.thenThrow(TargetGroupNotFoundException.builder().message("not found").build());
		when(ecs.listTaskDefinitions(any(ListTaskDefinitionsRequest.class)))
				.thenReturn(ListTaskDefinitionsResponse.builder().build());
		provider = new EcsComputeProvider(ecs, elb, SETTINGS);
		com.example.minipaas.domain.Service service = new com.example.minipaas.domain.Service(TENANT_ID, "demo", 1);
		revision = new Revision(service, 1, "nginx:1.27", 256, 512, 8080, "/",
				Map.of("MODE", "dev", "API_URL", "http://example"));
		spec = new ServiceSpec(service.getId(), TENANT_ID, "demo", 8080, "/");
	}

	@Test
	void namesResourcesAfterTenantAndService() {
		assertThat(EcsComputeProvider.resourceName(spec)).isEqualTo(FAMILY);
	}

	@Test
	void registersTaskDefinitionWhenTheFamilyDoesNotExist() {
		when(ecs.describeTaskDefinition(any(DescribeTaskDefinitionRequest.class)))
				.thenThrow(clientException("Unable to describe task definition."));
		when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class)))
				.thenReturn(registered(1));

		TaskDefinitionRef ref = provider.ensureTaskDefinition(spec, revision);

		assertThat(ref).isEqualTo(new TaskDefinitionRef(FAMILY, "1", spec.serviceId()));
		ArgumentCaptor<RegisterTaskDefinitionRequest> request = ArgumentCaptor.forClass(RegisterTaskDefinitionRequest.class);
		verify(ecs).registerTaskDefinition(request.capture());
		RegisterTaskDefinitionRequest sent = request.getValue();
		assertThat(sent.family()).isEqualTo(FAMILY);
		assertThat(sent.networkMode()).isEqualTo(NetworkMode.AWSVPC);
		assertThat(sent.requiresCompatibilities()).containsExactly(Compatibility.FARGATE);
		assertThat(sent.cpu()).isEqualTo("256");
		assertThat(sent.memory()).isEqualTo("512");
		assertThat(sent.executionRoleArn()).isEqualTo(SETTINGS.executionRoleArn());
		ContainerDefinition container = sent.containerDefinitions().get(0);
		assertThat(container.image()).isEqualTo("nginx:1.27");
		assertThat(container.portMappings().get(0).containerPort()).isEqualTo(8080);
		assertThat(container.environment()).extracting(KeyValuePair::name).containsExactly("API_URL", "MODE");
		assertThat(container.logConfiguration().options())
				.containsEntry("awslogs-group", "/mini-paas-dev/services")
				.containsEntry("awslogs-region", "eu-north-1")
				.containsEntry("awslogs-stream-prefix", FAMILY);
		assertThat(tags(sent.tags()))
				.containsEntry("managed-by", "paas")
				.containsEntry("tenant", TENANT_ID.toString())
				.containsEntry("service", spec.serviceId().toString())
				.containsEntry("paas-revision", revision.getId().toString());
	}

	@Test
	void injectsSecretsPinnedToTheirVersionAndNeverAsPlainEnvironment() {
		com.example.minipaas.domain.Service service = new com.example.minipaas.domain.Service(TENANT_ID, "demo", 1);
		String arn = "arn:aws:secretsmanager:eu-north-1:000000000000:secret:paas/t/s/DB_PASSWORD-AbCdEf";
		Revision withSecrets = new Revision(service, 2, "nginx:1.27", 256, 512, 8080, "/", Map.of("MODE", "dev"),
				Map.of("DB_PASSWORD", new SecretReference(arn, "version-1", java.time.Instant.now())));
		when(ecs.describeTaskDefinition(any(DescribeTaskDefinitionRequest.class)))
				.thenThrow(clientException("Unable to describe task definition."));
		when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class))).thenReturn(registered(1));

		provider.ensureTaskDefinition(new ServiceSpec(service.getId(), TENANT_ID, "demo", 8080, "/"), withSecrets);

		ArgumentCaptor<RegisterTaskDefinitionRequest> request = ArgumentCaptor.forClass(RegisterTaskDefinitionRequest.class);
		verify(ecs).registerTaskDefinition(request.capture());
		ContainerDefinition container = request.getValue().containerDefinitions().get(0);
		assertThat(container.secrets()).singleElement().satisfies(secret -> {
			assertThat(secret.name()).isEqualTo("DB_PASSWORD");
			assertThat(secret.valueFrom()).isEqualTo(arn + ":::version-1");
		});
		assertThat(container.environment()).extracting(KeyValuePair::name).containsExactly("MODE");
	}

	@Test
	void reusesLatestTaskDefinitionRegisteredForTheSameRevision() {
		when(ecs.describeTaskDefinition(any(DescribeTaskDefinitionRequest.class)))
				.thenReturn(latestTaskDefinition(3, revision.getId().toString(), spec.serviceId()));

		TaskDefinitionRef ref = provider.ensureTaskDefinition(spec, revision);

		assertThat(ref.revision()).isEqualTo("3");
		verify(ecs, never()).registerTaskDefinition(any(RegisterTaskDefinitionRequest.class));
	}

	@Test
	void registersNewTaskDefinitionWhenTheRevisionChanged() {
		when(ecs.describeTaskDefinition(any(DescribeTaskDefinitionRequest.class)))
				.thenReturn(latestTaskDefinition(3, UUID.randomUUID().toString(), spec.serviceId()));
		when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class)))
				.thenReturn(registered(4));

		assertThat(provider.ensureTaskDefinition(spec, revision).revision()).isEqualTo("4");
	}

	@Test
	void reusesAnOlderTaskDefinitionRegisteredForTheRevision() {
		// After a failed deployment the latest ECS revision is the broken one; the revision that
		// keeps serving is older and must be found, not registered again.
		when(ecs.describeTaskDefinition(any(DescribeTaskDefinitionRequest.class))).thenAnswer(invocation -> {
			String requested = invocation.<DescribeTaskDefinitionRequest>getArgument(0).taskDefinition();
			return requested.equals(FAMILY)
					? latestTaskDefinition(3, UUID.randomUUID().toString(), spec.serviceId())
					: latestTaskDefinition(2, revision.getId().toString(), spec.serviceId());
		});
		when(ecs.listTaskDefinitions(any(ListTaskDefinitionsRequest.class))).thenReturn(ListTaskDefinitionsResponse
				.builder()
				.taskDefinitionArns(TASK_DEFINITION_ARN_PREFIX + 3, TASK_DEFINITION_ARN_PREFIX + 2)
				.build());

		assertThat(provider.ensureTaskDefinition(spec, revision).revision()).isEqualTo("2");
		verify(ecs, never()).registerTaskDefinition(any(RegisterTaskDefinitionRequest.class));
	}

	@Test
	void registersOwnRevisionInAFamilyLeftByAnEarlierServiceWithTheSameName() {
		when(ecs.describeTaskDefinition(any(DescribeTaskDefinitionRequest.class)))
				.thenReturn(latestTaskDefinition(1, revision.getId().toString(), UUID.randomUUID()));
		when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class))).thenReturn(registered(2));

		assertThat(provider.ensureTaskDefinition(spec, revision).revision()).isEqualTo("2");
	}

	@Test
	void refusesTaskDefinitionFamilyNotManagedByThePlatform() {
		when(ecs.describeTaskDefinition(any(DescribeTaskDefinitionRequest.class)))
				.thenReturn(DescribeTaskDefinitionResponse.builder()
						.taskDefinition(TaskDefinition.builder().family(FAMILY).revision(1).build())
						.tags(tag("team", "someone-else"))
						.build());

		assertThatThrownBy(() -> provider.ensureTaskDefinition(spec, revision))
				.isInstanceOf(ProviderFailure.class)
				.hasMessageContaining("not managed by the platform");
		verify(ecs, never()).registerTaskDefinition(any(RegisterTaskDefinitionRequest.class));
	}

	@Test
	void createsFargateServiceWhenMissing() {
		when(ecs.describeServices(any(DescribeServicesRequest.class))).thenReturn(missingService());

		provider.ensureService(spec, taskDefinition(1), RoutingRef.unrouted(spec.serviceId()), 2);

		ArgumentCaptor<CreateServiceRequest> request = ArgumentCaptor.forClass(CreateServiceRequest.class);
		verify(ecs).createService(request.capture());
		CreateServiceRequest sent = request.getValue();
		assertThat(sent.cluster()).isEqualTo("mini-paas-dev");
		assertThat(sent.serviceName()).isEqualTo(FAMILY);
		assertThat(sent.taskDefinition()).isEqualTo(FAMILY + ":1");
		assertThat(sent.desiredCount()).isEqualTo(2);
		assertThat(sent.launchType()).isEqualTo(LaunchType.FARGATE);
		assertThat(sent.networkConfiguration().awsvpcConfiguration().subnets()).containsExactly("subnet-a", "subnet-b");
		assertThat(sent.networkConfiguration().awsvpcConfiguration().securityGroups()).containsExactly("sg-tasks");
		assertThat(sent.networkConfiguration().awsvpcConfiguration().assignPublicIp()).isEqualTo(AssignPublicIp.ENABLED);
		assertThat(sent.deploymentConfiguration().deploymentCircuitBreaker().enable()).isTrue();
		assertThat(sent.deploymentConfiguration().deploymentCircuitBreaker().rollback()).isTrue();
		assertThat(sent.propagateTags()).isEqualTo(PropagateTags.SERVICE);
		assertThat(tags(sent.tags())).containsEntry("managed-by", "paas").containsEntry("service", spec.serviceId().toString());
	}

	@Test
	void injectsAddonConnectionStringsUnpinnedNextToSecrets() {
		com.example.minipaas.domain.Service service = new com.example.minipaas.domain.Service(TENANT_ID, "demo", 1);
		String arn = "arn:aws:secretsmanager:eu-north-1:000000000000:secret:paas/t/s/API_KEY-AbCdEf";
		Revision withSecret = new Revision(service, 2, "nginx:1.27", 256, 512, 8080, "/", Map.of(),
				Map.of("API_KEY", new SecretReference(arn, "version-1", java.time.Instant.now())));
		String addonSecret = "arn:aws:secretsmanager:eu-north-1:000000000000:secret:paas/t/addons/a-XyZ:url::";
		when(ecs.describeTaskDefinition(any(DescribeTaskDefinitionRequest.class)))
				.thenThrow(clientException("Unable to describe task definition."));
		when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class))).thenReturn(registered(1));

		provider.ensureTaskDefinition(new ServiceSpec(service.getId(), TENANT_ID, "demo", 8080, "/",
				List.of(new AddonBinding("DATABASE_URL", addonSecret, "sg-db-clients"))), withSecret);

		ArgumentCaptor<RegisterTaskDefinitionRequest> request = ArgumentCaptor.forClass(RegisterTaskDefinitionRequest.class);
		verify(ecs).registerTaskDefinition(request.capture());
		ContainerDefinition container = request.getValue().containerDefinitions().get(0);
		assertThat(container.secrets()).extracting(secret -> secret.name() + "=" + secret.valueFrom())
				.containsExactly("API_KEY=" + arn + ":::version-1", "DATABASE_URL=" + addonSecret);
		assertThat(container.environment()).isEmpty();
	}

	@Test
	void givesTheTasksTheClientSecurityGroupOfEachAddonTheyNeed() {
		when(ecs.describeServices(any(DescribeServicesRequest.class))).thenReturn(missingService());
		ServiceSpec needsTwo = withAddons(spec, "sg-orders-clients", "sg-users-clients");

		provider.ensureService(needsTwo, taskDefinition(1), RoutingRef.unrouted(spec.serviceId()), 1);

		ArgumentCaptor<CreateServiceRequest> request = ArgumentCaptor.forClass(CreateServiceRequest.class);
		verify(ecs).createService(request.capture());
		assertThat(request.getValue().networkConfiguration().awsvpcConfiguration().securityGroups())
				.containsExactly("sg-tasks", "sg-orders-clients", "sg-users-clients");
	}

	@Test
	void changesTheSecurityGroupsInTheSameDeploymentAsTheTaskDefinition() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("ACTIVE", 1, 1, 1, DeploymentRolloutState.COMPLETED, spec.serviceId())));

		provider.ensureService(withAddons(spec, "sg-db-clients"), taskDefinition(2),
				RoutingRef.unrouted(spec.serviceId()), 1);

		ArgumentCaptor<UpdateServiceRequest> request = ArgumentCaptor.forClass(UpdateServiceRequest.class);
		verify(ecs).updateService(request.capture());
		assertThat(request.getValue().taskDefinition()).isEqualTo(FAMILY + ":2");
		assertThat(request.getValue().networkConfiguration().awsvpcConfiguration().securityGroups())
				.containsExactly("sg-tasks", "sg-db-clients");
	}

	@Test
	void leavesTheNetworkAloneWhenTheSecurityGroupsAlreadyMatch() {
		when(ecs.describeServices(any(DescribeServicesRequest.class))).thenReturn(existing(ecsService(
				"ACTIVE", 3, 1, 1, DeploymentRolloutState.COMPLETED, spec.serviceId(), List.of("sg-db-clients", "sg-tasks"))));

		provider.ensureService(withAddons(spec, "sg-db-clients"), taskDefinition(3),
				RoutingRef.unrouted(spec.serviceId()), 1);

		verify(ecs, never()).updateService(any(UpdateServiceRequest.class));
	}

	private static ServiceSpec withAddons(ServiceSpec spec, String... clientSecurityGroups) {
		List<AddonBinding> addons = java.util.stream.IntStream.range(0, clientSecurityGroups.length)
				.mapToObj(i -> new AddonBinding("DB_" + i + "_URL", "secret-" + i, clientSecurityGroups[i]))
				.toList();
		return new ServiceSpec(spec.serviceId(), spec.tenantId(), spec.name(), spec.port(), spec.healthCheckPath(), addons);
	}

	@Test
	void recreatesServiceThatIsInactive() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("INACTIVE", 1, 1, 0, null, UUID.randomUUID())));

		provider.ensureService(spec, taskDefinition(1), RoutingRef.unrouted(spec.serviceId()), 1);

		verify(ecs).createService(any(CreateServiceRequest.class));
	}

	@Test
	void updatesServiceWhenTaskDefinitionOrReplicasDiffer() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("ACTIVE", 1, 1, 1, DeploymentRolloutState.COMPLETED, spec.serviceId())));

		provider.ensureService(spec, taskDefinition(2), RoutingRef.unrouted(spec.serviceId()), 3);

		ArgumentCaptor<UpdateServiceRequest> request = ArgumentCaptor.forClass(UpdateServiceRequest.class);
		verify(ecs).updateService(request.capture());
		assertThat(request.getValue().taskDefinition()).isEqualTo(FAMILY + ":2");
		assertThat(request.getValue().desiredCount()).isEqualTo(3);
		verify(ecs, never()).createService(any(CreateServiceRequest.class));
	}

	@Test
	void leavesConvergedServiceUnchanged() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("ACTIVE", 12, 1, 1, DeploymentRolloutState.COMPLETED, spec.serviceId())));

		provider.ensureService(spec, taskDefinition(12), RoutingRef.unrouted(spec.serviceId()), 1);

		verify(ecs, never()).updateService(any(UpdateServiceRequest.class));
		verify(ecs, never()).createService(any(CreateServiceRequest.class));
	}

	@Test
	void doesNotConfuseTaskDefinitionRevisionsSharingASuffix() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("ACTIVE", 12, 1, 1, DeploymentRolloutState.COMPLETED, spec.serviceId())));

		provider.ensureService(spec, taskDefinition(2), RoutingRef.unrouted(spec.serviceId()), 1);

		verify(ecs).updateService(any(UpdateServiceRequest.class));
	}

	@Test
	void waitsWhileAServiceOfTheSameNameDrains() {
		// For example one deleted by hand, or an earlier service with the same name.
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("DRAINING", 1, 0, 1, null, UUID.randomUUID())));

		provider.ensureService(spec, taskDefinition(1), RoutingRef.unrouted(spec.serviceId()), 1);

		verify(ecs, never()).createService(any(CreateServiceRequest.class));
		verify(ecs, never()).updateService(any(UpdateServiceRequest.class));
		assertThat(provider.observe(spec, taskDefinition(1)).rollout()).isEqualTo(Rollout.ABSENT);
	}

	@Test
	void refusesServiceOwnedByAnotherPlatformService() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("ACTIVE", 1, 1, 1, DeploymentRolloutState.COMPLETED, UUID.randomUUID())));

		assertThatThrownBy(() -> provider.ensureService(spec, taskDefinition(2), RoutingRef.unrouted(spec.serviceId()), 1))
				.isInstanceOf(ProviderFailure.class)
				.hasMessageContaining("not managed by the platform");
		verify(ecs, never()).updateService(any(UpdateServiceRequest.class));
	}

	@Test
	void observesMissingServiceAsAbsent() {
		when(ecs.describeServices(any(DescribeServicesRequest.class))).thenReturn(missingService());

		assertThat(provider.observe(spec, taskDefinition(7)).rollout()).isEqualTo(Rollout.ABSENT);
	}

	@Test
	void observesCompletedRolloutOfTheExpectedTaskDefinition() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("ACTIVE", 7, 2, 2, DeploymentRolloutState.COMPLETED, spec.serviceId())));

		ObservedState observed = provider.observe(spec, taskDefinition(7));

		assertThat(observed.rollout()).isEqualTo(Rollout.COMPLETED);
		assertThat(observed.runningReplicas()).isEqualTo(2);
		assertThat(observed.taskDefinition()).isEqualTo(new TaskDefinitionRef(FAMILY, "7", spec.serviceId()));
	}

	@Test
	void observesRolloutInProgress() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("ACTIVE", 7, 1, 0, DeploymentRolloutState.IN_PROGRESS, spec.serviceId())));

		assertThat(provider.observe(spec, taskDefinition(7)).rollout()).isEqualTo(Rollout.IN_PROGRESS);
	}

	@Test
	void observesCircuitBreakerFailureWhileEcsRollsBack() {
		Service rollingBack = ecsService("ACTIVE", 7, 1, 1, null, spec.serviceId()).toBuilder()
				.deployments(
						Deployment.builder().status("PRIMARY").taskDefinition(TASK_DEFINITION_ARN_PREFIX + 7)
								.rolloutState(DeploymentRolloutState.IN_PROGRESS).build(),
						Deployment.builder().status("ACTIVE").taskDefinition(TASK_DEFINITION_ARN_PREFIX + 8)
								.rolloutState(DeploymentRolloutState.FAILED)
								.rolloutStateReason("ECS deployment circuit breaker: tasks failed to start.").build())
				.build();
		when(ecs.describeServices(any(DescribeServicesRequest.class))).thenReturn(existing(rollingBack));

		ObservedState failed = provider.observe(spec, taskDefinition(8));
		assertThat(failed.rollout()).isEqualTo(Rollout.FAILED);
		assertThat(failed.message()).contains("circuit breaker");
		assertThat(failed.taskDefinition().revision()).isEqualTo("7");

		assertThat(provider.observe(spec, taskDefinition(7)).rollout())
				.as("the rollback itself").isEqualTo(Rollout.IN_PROGRESS);
	}

	@Test
	void reportsAnotherTaskDefinitionWithTheFailureEvent() {
		Service rolledBack = ecsService("ACTIVE", 7, 1, 1, DeploymentRolloutState.COMPLETED, spec.serviceId())
				.toBuilder()
				.events(
						ServiceEvent.builder().message("(service x) has reached a steady state.").build(),
						ServiceEvent.builder().message("(service x) (deployment ecs-svc/1) deployment failed: tasks failed to start.").build())
				.build();
		when(ecs.describeServices(any(DescribeServicesRequest.class))).thenReturn(existing(rolledBack));

		ObservedState observed = provider.observe(spec, taskDefinition(8));

		assertThat(observed.rollout()).isEqualTo(Rollout.OTHER_REVISION);
		assertThat(observed.message()).contains("deployment failed: tasks failed to start");
	}

	@Test
	void teardownFirstDeletesTheEcsServiceWithForce() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("ACTIVE", 1, 1, 1, DeploymentRolloutState.COMPLETED, spec.serviceId())));

		assertThat(provider.deleteService(spec)).as("still draining").isFalse();

		ArgumentCaptor<DeleteServiceRequest> request = ArgumentCaptor.forClass(DeleteServiceRequest.class);
		verify(ecs).deleteService(request.capture());
		assertThat(request.getValue().service()).isEqualTo(FAMILY);
		assertThat(request.getValue().force()).isTrue();
		verify(elb, never()).deleteTargetGroup(any(DeleteTargetGroupRequest.class));
	}

	@Test
	void teardownWaitsWhileTheServiceDrains() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("DRAINING", 1, 0, 1, null, spec.serviceId())));

		assertThat(provider.deleteService(spec)).isFalse();

		verify(ecs, never()).deleteService(any(DeleteServiceRequest.class));
		verify(elb, never()).deleteRule(any(DeleteRuleRequest.class));
	}

	@Test
	void teardownWaitsWhileTheTargetGroupIsInUse() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("INACTIVE", 1, 0, 0, null, spec.serviceId())));
		ownedTargetGroup();
		when(elb.deleteTargetGroup(any(DeleteTargetGroupRequest.class)))
				.thenThrow(ResourceInUseException.builder().message("in use").build());

		assertThat(provider.deleteService(spec)).isFalse();

		verify(ecs, never()).deregisterTaskDefinition(any(DeregisterTaskDefinitionRequest.class));
	}

	@Test
	void teardownRemovesRoutingThenDeregistersOwnTaskDefinitions() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("INACTIVE", 2, 0, 0, null, spec.serviceId())));
		ownedTargetGroup();
		when(ecs.listTaskDefinitions(any(ListTaskDefinitionsRequest.class))).thenReturn(ListTaskDefinitionsResponse
				.builder()
				.taskDefinitionArns(TASK_DEFINITION_ARN_PREFIX + 2, TASK_DEFINITION_ARN_PREFIX + 1)
				.build());
		when(ecs.describeTaskDefinition(any(DescribeTaskDefinitionRequest.class))).thenAnswer(invocation -> {
			String requested = invocation.<DescribeTaskDefinitionRequest>getArgument(0).taskDefinition();
			// Revision 1 belongs to an earlier service with the same name.
			return requested.endsWith(":2")
					? latestTaskDefinition(2, revision.getId().toString(), spec.serviceId())
					: latestTaskDefinition(1, UUID.randomUUID().toString(), UUID.randomUUID());
		});

		assertThat(provider.deleteService(spec)).isTrue();

		verify(elb).deleteTargetGroup(any(DeleteTargetGroupRequest.class));
		verify(ecs).deregisterTaskDefinition(DeregisterTaskDefinitionRequest.builder()
				.taskDefinition(TASK_DEFINITION_ARN_PREFIX + 2).build());
		verify(ecs, never()).deregisterTaskDefinition(DeregisterTaskDefinitionRequest.builder()
				.taskDefinition(TASK_DEFINITION_ARN_PREFIX + 1).build());
	}

	private void ownedTargetGroup() {
		org.mockito.Mockito.reset(elb);
		when(elb.describeRules(any(DescribeRulesRequest.class))).thenReturn(DescribeRulesResponse.builder().build());
		when(elb.describeTargetGroups(any(DescribeTargetGroupsRequest.class))).thenReturn(DescribeTargetGroupsResponse
				.builder()
				.targetGroups(TargetGroup.builder().targetGroupArn(TARGET_GROUP_ARN).build())
				.build());
		when(elb.describeTags(any(DescribeTagsRequest.class))).thenReturn(DescribeTagsResponse.builder()
				.tagDescriptions(TagDescription.builder().tags(
						software.amazon.awssdk.services.elasticloadbalancingv2.model.Tag.builder()
								.key("managed-by").value("paas").build(),
						software.amazon.awssdk.services.elasticloadbalancingv2.model.Tag.builder()
								.key("service").value(spec.serviceId().toString()).build())
						.build())
				.build());
	}

	@Test
	void deleteOfMissingServiceIsANoOp() {
		when(ecs.describeServices(any(DescribeServicesRequest.class))).thenReturn(missingService());

		provider.deleteService(spec);

		verify(ecs, never()).deleteService(any(DeleteServiceRequest.class));
		verify(elb, never()).deleteRule(any(DeleteRuleRequest.class));
		verify(elb, never()).deleteTargetGroup(any(DeleteTargetGroupRequest.class));
	}

	@Test
	void createsServiceBehindTheTargetGroup() {
		when(ecs.describeServices(any(DescribeServicesRequest.class))).thenReturn(missingService());

		provider.ensureService(spec, taskDefinition(1), routed(), 1);

		ArgumentCaptor<CreateServiceRequest> request = ArgumentCaptor.forClass(CreateServiceRequest.class);
		verify(ecs).createService(request.capture());
		assertThat(request.getValue().loadBalancers()).singleElement().satisfies(lb -> {
			assertThat(lb.targetGroupArn()).isEqualTo(TARGET_GROUP_ARN);
			assertThat(lb.containerName()).isEqualTo("app");
			assertThat(lb.containerPort()).isEqualTo(8080);
		});
		assertThat(request.getValue().healthCheckGracePeriodSeconds()).isEqualTo(30);
	}

	@Test
	void attachesTheTargetGroupToARunningServiceWithoutOne() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("ACTIVE", 1, 1, 1, DeploymentRolloutState.COMPLETED, spec.serviceId())));

		provider.ensureService(spec, taskDefinition(1), routed(), 1);

		ArgumentCaptor<UpdateServiceRequest> request = ArgumentCaptor.forClass(UpdateServiceRequest.class);
		verify(ecs).updateService(request.capture());
		assertThat(request.getValue().loadBalancers()).singleElement()
				.satisfies(lb -> assertThat(lb.targetGroupArn()).isEqualTo(TARGET_GROUP_ARN));
	}

	@Test
	void leavesServiceAlreadyBehindTheTargetGroupUnchanged() {
		Service routedService = ecsService("ACTIVE", 1, 1, 1, DeploymentRolloutState.COMPLETED, spec.serviceId())
				.toBuilder()
				.loadBalancers(software.amazon.awssdk.services.ecs.model.LoadBalancer.builder()
						.targetGroupArn(TARGET_GROUP_ARN).containerName("app").containerPort(8080).build())
				.build();
		when(ecs.describeServices(any(DescribeServicesRequest.class))).thenReturn(existing(routedService));

		provider.ensureService(spec, taskDefinition(1), routed(), 1);

		verify(ecs, never()).updateService(any(UpdateServiceRequest.class));
	}

	private RoutingRef routed() {
		return new RoutingRef(TARGET_GROUP_ARN, "arn:rule", spec.serviceId(), "http://demo-00000000.paas.local");
	}

	@Test
	void wrapsAwsErrorsAsProviderFailures() {
		when(ecs.describeServices(any(DescribeServicesRequest.class))).thenThrow(EcsException.builder()
				.awsErrorDetails(AwsErrorDetails.builder()
						.errorCode("ThrottlingException")
						.errorMessage("Rate exceeded")
						.build())
				.build());

		assertThatThrownBy(() -> provider.observe(spec, taskDefinition(1)))
				.isInstanceOf(ProviderFailure.class)
				.hasMessage("OBSERVE failed: ThrottlingException: Rate exceeded");
	}

	private TaskDefinitionRef taskDefinition(int ecsRevision) {
		return new TaskDefinitionRef(FAMILY, String.valueOf(ecsRevision), spec.serviceId());
	}

	private static RegisterTaskDefinitionResponse registered(int ecsRevision) {
		return RegisterTaskDefinitionResponse.builder()
				.taskDefinition(TaskDefinition.builder().family(FAMILY).revision(ecsRevision).build())
				.build();
	}

	private static DescribeTaskDefinitionResponse latestTaskDefinition(
			int ecsRevision, String platformRevision, UUID owner) {
		return DescribeTaskDefinitionResponse.builder()
				.taskDefinition(TaskDefinition.builder().family(FAMILY).revision(ecsRevision).build())
				.tags(java.util.stream.Stream.concat(ownerTags(owner).stream(),
						java.util.stream.Stream.of(tag("paas-revision", platformRevision))).toList())
				.build();
	}

	private static DescribeServicesResponse missingService() {
		return DescribeServicesResponse.builder()
				.failures(Failure.builder().arn("arn:aws:ecs:eu-north-1:000000000000:service/" + FAMILY)
						.reason("MISSING").build())
				.build();
	}

	private static DescribeServicesResponse existing(Service service) {
		return DescribeServicesResponse.builder().services(service).build();
	}

	private static Service ecsService(
			String status, int ecsRevision, int desired, int running, DeploymentRolloutState rollout, UUID owner) {
		return ecsService(status, ecsRevision, desired, running, rollout, owner, List.of("sg-tasks"));
	}

	private static Service ecsService(String status, int ecsRevision, int desired, int running,
			DeploymentRolloutState rollout, UUID owner, List<String> securityGroups) {
		Service.Builder builder = Service.builder()
				.serviceName(FAMILY)
				.status(status)
				.taskDefinition(TASK_DEFINITION_ARN_PREFIX + ecsRevision)
				.desiredCount(desired)
				.runningCount(running)
				.networkConfiguration(NetworkConfiguration.builder()
						.awsvpcConfiguration(AwsVpcConfiguration.builder()
								.subnets("subnet-a", "subnet-b")
								.securityGroups(securityGroups)
								.build())
						.build())
				.tags(ownerTags(owner));
		if (rollout != null) {
			builder.deployments(Deployment.builder()
					.status("PRIMARY")
					.taskDefinition(TASK_DEFINITION_ARN_PREFIX + ecsRevision)
					.rolloutState(rollout)
					.build());
		}
		return builder.build();
	}

	private static List<Tag> ownerTags(UUID owner) {
		return List.of(tag("managed-by", "paas"), tag("service", owner.toString()));
	}

	private static Tag tag(String key, String value) {
		return Tag.builder().key(key).value(value).build();
	}

	private static ClientException clientException(String message) {
		return (ClientException) ClientException.builder()
				.awsErrorDetails(AwsErrorDetails.builder().errorCode("ClientException").errorMessage(message).build())
				.build();
	}

	private static Map<String, String> tags(List<Tag> tags) {
		return tags.stream().collect(java.util.stream.Collectors.toMap(Tag::key, Tag::value));
	}
}
