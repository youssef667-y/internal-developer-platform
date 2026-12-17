package com.example.minipaas.provider.ecs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.minipaas.domain.Revision;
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
	void refusesTaskDefinitionFamilyOwnedByAnotherService() {
		when(ecs.describeTaskDefinition(any(DescribeTaskDefinitionRequest.class)))
				.thenReturn(latestTaskDefinition(1, revision.getId().toString(), UUID.randomUUID()));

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
	void failsWhileServiceIsDraining() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("DRAINING", 1, 0, 1, null, spec.serviceId())));

		assertThatThrownBy(() -> provider.ensureService(spec, taskDefinition(1), RoutingRef.unrouted(spec.serviceId()), 1))
				.isInstanceOf(ProviderFailure.class)
				.hasMessageContaining("still being deleted");
		verify(ecs, never()).createService(any(CreateServiceRequest.class));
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

		assertThat(provider.observe(spec).exists()).isFalse();
	}

	@Test
	void observesCompletedRolloutAsComplete() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("ACTIVE", 7, 2, 2, DeploymentRolloutState.COMPLETED, spec.serviceId())));

		ObservedState observed = provider.observe(spec);

		assertThat(observed.deploymentComplete()).isTrue();
		assertThat(observed.taskDefinition()).isEqualTo(new TaskDefinitionRef(FAMILY, "7", spec.serviceId()));
	}

	@Test
	void observesRolloutInProgressAsIncomplete() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("ACTIVE", 7, 1, 0, DeploymentRolloutState.IN_PROGRESS, spec.serviceId())));

		ObservedState observed = provider.observe(spec);

		assertThat(observed.exists()).isTrue();
		assertThat(observed.deploymentComplete()).isFalse();
	}

	@Test
	void deletesActiveServiceWithForce() {
		when(ecs.describeServices(any(DescribeServicesRequest.class)))
				.thenReturn(existing(ecsService("ACTIVE", 1, 1, 1, DeploymentRolloutState.COMPLETED, spec.serviceId())));

		provider.deleteService(spec);

		ArgumentCaptor<DeleteServiceRequest> request = ArgumentCaptor.forClass(DeleteServiceRequest.class);
		verify(ecs).deleteService(request.capture());
		assertThat(request.getValue().service()).isEqualTo(FAMILY);
		assertThat(request.getValue().force()).isTrue();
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

		assertThatThrownBy(() -> provider.observe(spec))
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
		Service.Builder builder = Service.builder()
				.serviceName(FAMILY)
				.status(status)
				.taskDefinition(TASK_DEFINITION_ARN_PREFIX + ecsRevision)
				.desiredCount(desired)
				.runningCount(running)
				.tags(ownerTags(owner));
		if (rollout != null) {
			builder.deployments(Deployment.builder().status("PRIMARY").rolloutState(rollout).build());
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
