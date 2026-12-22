package com.example.minipaas.provider.ecs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.RoutingRef;
import com.example.minipaas.provider.ServiceSpec;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Action;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.CreateRuleRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.CreateRuleResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.CreateTargetGroupRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.CreateTargetGroupResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DeleteRuleRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DeleteTargetGroupRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeRulesRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeRulesResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeTagsRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeTagsResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeTargetGroupsRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeTargetGroupsResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.HostHeaderConditionConfig;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.HttpHeaderConditionConfig;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ModifyRuleRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ModifyTargetGroupAttributesRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ModifyTargetGroupRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.PriorityInUseException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ProtocolEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Rule;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.RuleCondition;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Tag;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TagDescription;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroup;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroupNotFoundException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetTypeEnum;

class AlbRouterTest {

	private static final UUID TENANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
	private static final UUID SERVICE_ID = UUID.fromString("0797d9bc-75f5-4a71-8a92-6e22daf26c6c");
	private static final String LISTENER_ARN = "arn:aws:elasticloadbalancing:eu-north-1:000000000000:listener/app/lb/1/2";
	private static final String TARGET_GROUP_ARN = "arn:aws:elasticloadbalancing:eu-north-1:000000000000:targetgroup/tg/1";
	private static final String RULE_ARN = "arn:aws:elasticloadbalancing:eu-north-1:000000000000:listener-rule/app/lb/1/2/3";
	private static final String HOST = "hello-00000000.paas.local";

	private ElasticLoadBalancingV2Client elb;
	private AlbRouter router;
	private final ServiceSpec spec = new ServiceSpec(SERVICE_ID, TENANT_ID, "hello", 8080, "/health");

	@BeforeEach
	void setUp() {
		elb = mock(ElasticLoadBalancingV2Client.class);
		router = new AlbRouter(elb, new EcsSettings("eu-north-1", "mini-paas-dev", List.of("subnet-a"),
				List.of("sg-tasks"), "arn:aws:iam::000000000000:role/execution", "/mini-paas-dev/services", true,
				"vpc-1", LISTENER_ARN, null));
		when(elb.describeTags(any(DescribeTagsRequest.class))).thenReturn(tagsOwnedBy(SERVICE_ID));
	}

	@Test
	void namesTargetGroupsWithinTheThirtyTwoCharacterLimit() {
		assertThat(AlbRouter.targetGroupName(spec)).isEqualTo("paas-0797d9bc75f54a718a926e22daf").hasSize(32);
		assertThat(router.host(spec)).isEqualTo(HOST);
	}

	@Test
	void createsTargetGroupAndRuleWhenMissing() {
		targetGroupMissing();
		when(elb.createTargetGroup(any(CreateTargetGroupRequest.class))).thenReturn(CreateTargetGroupResponse.builder()
				.targetGroups(TargetGroup.builder().targetGroupArn(TARGET_GROUP_ARN).build()).build());
		when(elb.describeRules(any(DescribeRulesRequest.class))).thenReturn(rules(
				Rule.builder().ruleArn("default").priority("default").build(),
				Rule.builder().ruleArn("other-1").priority("1").build(),
				Rule.builder().ruleArn("other-3").priority("3").build()));
		when(elb.createRule(any(CreateRuleRequest.class)))
				.thenReturn(CreateRuleResponse.builder().rules(Rule.builder().ruleArn(RULE_ARN).build()).build());

		RoutingRef routing = router.ensure(spec);

		assertThat(routing).isEqualTo(new RoutingRef(TARGET_GROUP_ARN, RULE_ARN, SERVICE_ID, "http://" + HOST));
		ArgumentCaptor<CreateTargetGroupRequest> targetGroup = ArgumentCaptor.forClass(CreateTargetGroupRequest.class);
		verify(elb).createTargetGroup(targetGroup.capture());
		assertThat(targetGroup.getValue().name()).isEqualTo(AlbRouter.targetGroupName(spec));
		assertThat(targetGroup.getValue().targetType()).isEqualTo(TargetTypeEnum.IP);
		assertThat(targetGroup.getValue().protocol()).isEqualTo(ProtocolEnum.HTTP);
		assertThat(targetGroup.getValue().port()).isEqualTo(8080);
		assertThat(targetGroup.getValue().vpcId()).isEqualTo("vpc-1");
		assertThat(targetGroup.getValue().healthCheckPath()).isEqualTo("/health");
		assertThat(targetGroup.getValue().tags()).extracting(Tag::key).contains("managed-by", "tenant", "service");
		verify(elb).modifyTargetGroupAttributes(any(ModifyTargetGroupAttributesRequest.class));

		ArgumentCaptor<CreateRuleRequest> rule = ArgumentCaptor.forClass(CreateRuleRequest.class);
		verify(elb, times(2)).createRule(rule.capture());
		CreateRuleRequest byHost = rule.getAllValues().get(0);
		assertThat(byHost.priority()).as("lowest free priority").isEqualTo(2);
		assertThat(byHost.conditions().get(0).hostHeaderConfig().values()).containsExactly(HOST);
		assertThat(byHost.actions().get(0).targetGroupArn()).isEqualTo(TARGET_GROUP_ARN);
		CreateRuleRequest byHeader = rule.getAllValues().get(1);
		assertThat(byHeader.conditions().get(0).httpHeaderConfig().httpHeaderName())
				.as("static sites reach the service through CloudFront with this header (ADR 0024)")
				.isEqualTo("X-Paas-Service-Host");
		assertThat(byHeader.conditions().get(0).httpHeaderConfig().values()).containsExactly(HOST);
		assertThat(byHeader.actions().get(0).targetGroupArn()).isEqualTo(TARGET_GROUP_ARN);
		assertThat(byHeader.tags()).extracting(Tag::key).contains("managed-by", "tenant", "service");
	}

	@Test
	void reusesExistingTargetGroupAndRule() {
		targetGroupExists("/health");
		when(elb.describeRules(any(DescribeRulesRequest.class)))
				.thenReturn(rules(ruleFor(HOST, TARGET_GROUP_ARN), headerRuleFor(HOST, TARGET_GROUP_ARN)));

		RoutingRef routing = router.ensure(spec);

		assertThat(routing.listenerRuleArn()).isEqualTo(RULE_ARN);
		verify(elb, never()).createTargetGroup(any(CreateTargetGroupRequest.class));
		verify(elb, never()).modifyTargetGroup(any(ModifyTargetGroupRequest.class));
		verify(elb, never()).createRule(any(CreateRuleRequest.class));
		verify(elb, never()).modifyRule(any(ModifyRuleRequest.class));
	}

	@Test
	void updatesHealthCheckPathAndRepairsTheForwardTarget() {
		targetGroupExists("/old");
		when(elb.describeRules(any(DescribeRulesRequest.class)))
				.thenReturn(rules(ruleFor(HOST, "arn:somewhere-else"), headerRuleFor(HOST, TARGET_GROUP_ARN)));

		router.ensure(spec);

		ArgumentCaptor<ModifyTargetGroupRequest> targetGroup = ArgumentCaptor.forClass(ModifyTargetGroupRequest.class);
		verify(elb).modifyTargetGroup(targetGroup.capture());
		assertThat(targetGroup.getValue().healthCheckPath()).isEqualTo("/health");
		ArgumentCaptor<ModifyRuleRequest> rule = ArgumentCaptor.forClass(ModifyRuleRequest.class);
		verify(elb).modifyRule(rule.capture());
		assertThat(rule.getValue().ruleArn()).isEqualTo(RULE_ARN);
		assertThat(rule.getValue().actions().get(0).targetGroupArn()).isEqualTo(TARGET_GROUP_ARN);
		verify(elb, never()).createRule(any(CreateRuleRequest.class));
	}

	@Test
	void retriesWhenAnotherRuleTakesThePriorityFirst() {
		targetGroupExists("/health");
		when(elb.describeRules(any(DescribeRulesRequest.class))).thenReturn(rules());
		when(elb.createRule(any(CreateRuleRequest.class)))
				.thenThrow(PriorityInUseException.builder().message("in use").build())
				.thenReturn(CreateRuleResponse.builder().rules(Rule.builder().ruleArn(RULE_ARN).build()).build());

		assertThat(router.ensure(spec).listenerRuleArn()).isEqualTo(RULE_ARN);
		verify(elb, times(3)).createRule(any(CreateRuleRequest.class));
	}

	@Test
	void refusesATargetGroupOwnedByAnotherService() {
		targetGroupExists("/health");
		when(elb.describeTags(any(DescribeTagsRequest.class))).thenReturn(tagsOwnedBy(UUID.randomUUID()));

		assertThatThrownBy(() -> router.ensure(spec))
				.isInstanceOf(ProviderFailure.class)
				.hasMessageContaining("not managed by the platform");
		verify(elb, never()).createRule(any(CreateRuleRequest.class));
	}

	@Test
	void deletesRuleThenTargetGroup() {
		targetGroupExists("/health");
		when(elb.describeRules(any(DescribeRulesRequest.class)))
				.thenReturn(rules(ruleFor(HOST, TARGET_GROUP_ARN), headerRuleFor(HOST, TARGET_GROUP_ARN)));

		assertThat(router.delete(spec)).isTrue();

		verify(elb).deleteRule(DeleteRuleRequest.builder().ruleArn(RULE_ARN + "-header").build());
		verify(elb).deleteRule(DeleteRuleRequest.builder().ruleArn(RULE_ARN).build());
		verify(elb).deleteTargetGroup(DeleteTargetGroupRequest.builder().targetGroupArn(TARGET_GROUP_ARN).build());
	}

	@Test
	void deleteIsANoOpWhenRoutingIsAlreadyGone() {
		targetGroupMissing();
		when(elb.describeRules(any(DescribeRulesRequest.class))).thenReturn(rules());

		assertThat(router.delete(spec)).isTrue();

		verify(elb, never()).deleteRule(any(DeleteRuleRequest.class));
		verify(elb, never()).deleteTargetGroup(any(DeleteTargetGroupRequest.class));
	}

	private void targetGroupMissing() {
		when(elb.describeTargetGroups(any(DescribeTargetGroupsRequest.class)))
				.thenThrow(TargetGroupNotFoundException.builder().message("not found").build());
	}

	private void targetGroupExists(String healthCheckPath) {
		when(elb.describeTargetGroups(any(DescribeTargetGroupsRequest.class))).thenReturn(
				DescribeTargetGroupsResponse.builder().targetGroups(TargetGroup.builder()
						.targetGroupArn(TARGET_GROUP_ARN)
						.healthCheckPath(healthCheckPath)
						.build()).build());
	}

	private static Rule ruleFor(String host, String targetGroupArn) {
		return Rule.builder()
				.ruleArn(RULE_ARN)
				.priority("4")
				.conditions(RuleCondition.builder()
						.field("host-header")
						.hostHeaderConfig(HostHeaderConditionConfig.builder().values(host).build())
						.build())
				.actions(Action.builder().type(ActionTypeEnum.FORWARD).targetGroupArn(targetGroupArn).build())
				.build();
	}

	private static Rule headerRuleFor(String host, String targetGroupArn) {
		return Rule.builder()
				.ruleArn(RULE_ARN + "-header")
				.priority("5")
				.conditions(RuleCondition.builder()
						.field("http-header")
						.httpHeaderConfig(HttpHeaderConditionConfig.builder()
								.httpHeaderName("X-Paas-Service-Host")
								.values(host)
								.build())
						.build())
				.actions(Action.builder().type(ActionTypeEnum.FORWARD).targetGroupArn(targetGroupArn).build())
				.build();
	}

	private static DescribeRulesResponse rules(Rule... rules) {
		return DescribeRulesResponse.builder().rules(rules).build();
	}

	private static DescribeTagsResponse tagsOwnedBy(UUID serviceId) {
		return DescribeTagsResponse.builder().tagDescriptions(TagDescription.builder().tags(
				Tag.builder().key("managed-by").value("paas").build(),
				Tag.builder().key("service").value(serviceId.toString()).build()).build()).build();
	}
}
