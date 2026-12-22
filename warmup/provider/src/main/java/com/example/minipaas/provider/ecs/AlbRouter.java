package com.example.minipaas.provider.ecs;

import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import com.example.minipaas.provider.RoutingRef;
import com.example.minipaas.provider.ServiceSpec;
import com.example.minipaas.provider.site.SiteProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Action;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.CreateRuleRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.CreateTargetGroupRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DeleteRuleRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DeleteTargetGroupRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeRulesRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeRulesResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeTagsRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeTargetGroupsRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.HostHeaderConditionConfig;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.HttpHeaderConditionConfig;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Matcher;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ModifyRuleRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ModifyTargetGroupAttributesRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ModifyTargetGroupRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.PriorityInUseException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ResourceInUseException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ProtocolEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Rule;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.RuleCondition;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Tag;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroup;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroupAttribute;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroupNotFoundException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetTypeEnum;

/**
 * Routes each service through the shared ALB: one target group (IP targets, filled by ECS) and
 * two listener rules forwarding to it:
 * <ul>
 *   <li>the host {@code {name}-{tenantShort}.{baseDomain}}, for browsers and clients;</li>
 *   <li>the header {@link SiteProvider#SERVICE_HOST_HEADER} with that host as its value, for the
 *       {@code /api/*} requests of a static site (ADR 0024): CloudFront reaches the ALB by the
 *       ALB's own name and cannot set the Host header, but it can add a header.</li>
 * </ul>
 *
 * <p>Target groups are found by a deterministic name derived from the service id, because their
 * names are limited to 32 characters. Listener rules are found by their condition's value. All of
 * them carry ownership tags, checked before anything is changed or deleted.
 */
class AlbRouter {

	static final int MAX_PRIORITY_ATTEMPTS = 5;
	private static final int DEREGISTRATION_DELAY_SECONDS = 30;

	private final ElasticLoadBalancingV2Client elb;
	private final EcsSettings settings;

	AlbRouter(ElasticLoadBalancingV2Client elb, EcsSettings settings) {
		this.elb = elb;
		this.settings = settings;
	}

	/**
	 * Target group names allow 32 characters: {@code paas-} plus 27 hex digits of the service id.
	 */
	static String targetGroupName(ServiceSpec spec) {
		return "paas-" + spec.serviceId().toString().replace("-", "").substring(0, 27);
	}

	String host(ServiceSpec spec) {
		return spec.name() + "-" + spec.tenantId().toString().substring(0, 8) + "." + settings.baseDomain();
	}

	RoutingRef ensure(ServiceSpec spec) {
		ProviderOperation operation = ProviderOperation.ENSURE_ROUTING;
		String targetGroupArn = ensureTargetGroup(spec, operation);
		String ruleArn = ensureRule(spec, targetGroupArn, operation, byHost(host(spec)));
		ensureRule(spec, targetGroupArn, operation, byHeader(host(spec)));
		return new RoutingRef(targetGroupArn, ruleArn, spec.serviceId(), "http://" + host(spec));
	}

	/**
	 * Removes the listener rule, then the target group.
	 *
	 * @return false while AWS still considers the target group in use, for example until the ECS
	 *         service is fully gone; the caller tries again later
	 */
	boolean delete(ServiceSpec spec) {
		ProviderOperation operation = ProviderOperation.DELETE_SERVICE;
		for (Match match : List.of(byHeader(host(spec)), byHost(host(spec)))) {
			Optional<Rule> rule = findRule(match);
			if (rule.isPresent()) {
				requireOwnedBy(spec, rule.get().ruleArn(), operation, "Listener rule for " + match.description());
				elb.deleteRule(DeleteRuleRequest.builder().ruleArn(rule.get().ruleArn()).build());
			}
		}
		Optional<TargetGroup> targetGroup = findTargetGroup(targetGroupName(spec));
		if (targetGroup.isPresent()) {
			requireOwnedBy(spec, targetGroup.get().targetGroupArn(), operation, "Target group " + targetGroupName(spec));
			try {
				elb.deleteTargetGroup(DeleteTargetGroupRequest.builder()
						.targetGroupArn(targetGroup.get().targetGroupArn())
						.build());
			} catch (ResourceInUseException stillInUse) {
				return false;
			}
		}
		return true;
	}

	private String ensureTargetGroup(ServiceSpec spec, ProviderOperation operation) {
		String name = targetGroupName(spec);
		Optional<TargetGroup> existing = findTargetGroup(name);
		if (existing.isEmpty()) {
			TargetGroup created = elb.createTargetGroup(CreateTargetGroupRequest.builder()
							.name(name)
							.protocol(ProtocolEnum.HTTP)
							.port(spec.port())
							.vpcId(settings.vpcId())
							.targetType(TargetTypeEnum.IP)
							.healthCheckEnabled(true)
							.healthCheckProtocol(ProtocolEnum.HTTP)
							.healthCheckPath(spec.healthCheckPath())
							.healthCheckIntervalSeconds(15)
							.healthyThresholdCount(2)
							.unhealthyThresholdCount(3)
							.matcher(Matcher.builder().httpCode("200-399").build())
							.tags(ownerTags(spec))
							.build())
					.targetGroups()
					.get(0);
			// The default 300s keeps draining tasks registered for five minutes on every deploy.
			elb.modifyTargetGroupAttributes(ModifyTargetGroupAttributesRequest.builder()
					.targetGroupArn(created.targetGroupArn())
					.attributes(TargetGroupAttribute.builder()
							.key("deregistration_delay.timeout_seconds")
							.value(String.valueOf(DEREGISTRATION_DELAY_SECONDS))
							.build())
					.build());
			return created.targetGroupArn();
		}

		TargetGroup targetGroup = existing.get();
		requireOwnedBy(spec, targetGroup.targetGroupArn(), operation, "Target group " + name);
		if (!spec.healthCheckPath().equals(targetGroup.healthCheckPath())) {
			elb.modifyTargetGroup(ModifyTargetGroupRequest.builder()
					.targetGroupArn(targetGroup.targetGroupArn())
					.healthCheckPath(spec.healthCheckPath())
					.build());
		}
		return targetGroup.targetGroupArn();
	}

	private String ensureRule(ServiceSpec spec, String targetGroupArn, ProviderOperation operation, Match match) {
		Optional<Rule> existing = findRule(match);
		if (existing.isPresent()) {
			Rule rule = existing.get();
			requireOwnedBy(spec, rule.ruleArn(), operation, "Listener rule for " + match.description());
			if (!targetGroupArn.equals(forwardTarget(rule))) {
				elb.modifyRule(ModifyRuleRequest.builder()
						.ruleArn(rule.ruleArn())
						.actions(forwardTo(targetGroupArn))
						.build());
			}
			return rule.ruleArn();
		}

		// Priorities must be unique per listener. Take the lowest free one; if a concurrent
		// creation takes it first, look again.
		for (int attempt = 1; attempt <= MAX_PRIORITY_ATTEMPTS; attempt++) {
			int priority = lowestFreePriority();
			try {
				return elb.createRule(CreateRuleRequest.builder()
								.listenerArn(settings.listenerArn())
								.priority(priority)
								.conditions(match.condition())
								.actions(forwardTo(targetGroupArn))
								.tags(ownerTags(spec))
								.build())
						.rules()
						.get(0)
						.ruleArn();
			} catch (PriorityInUseException exception) {
				// Retry with a fresh view of the listener.
			}
		}
		throw new ProviderFailure(operation, "no free listener rule priority after " + MAX_PRIORITY_ATTEMPTS + " attempts");
	}

	private Optional<TargetGroup> findTargetGroup(String name) {
		try {
			return elb.describeTargetGroups(DescribeTargetGroupsRequest.builder().names(name).build())
					.targetGroups()
					.stream()
					.findFirst();
		} catch (TargetGroupNotFoundException exception) {
			return Optional.empty();
		}
	}

	private Optional<Rule> findRule(Match match) {
		return listRules().stream()
				.filter(rule -> rule.conditions().stream().anyMatch(match.test()))
				.findFirst();
	}

	private static Match byHost(String host) {
		return new Match("host " + host,
				RuleCondition.builder()
						.field("host-header")
						.hostHeaderConfig(HostHeaderConditionConfig.builder().values(host).build())
						.build(),
				condition -> hostValues(condition).contains(host));
	}

	private static Match byHeader(String host) {
		return new Match(SiteProvider.SERVICE_HOST_HEADER + ": " + host,
				RuleCondition.builder()
						.field("http-header")
						.httpHeaderConfig(HttpHeaderConditionConfig.builder()
								.httpHeaderName(SiteProvider.SERVICE_HOST_HEADER)
								.values(host)
								.build())
						.build(),
				condition -> "http-header".equals(condition.field())
						&& condition.httpHeaderConfig() != null
						&& SiteProvider.SERVICE_HOST_HEADER.equalsIgnoreCase(condition.httpHeaderConfig().httpHeaderName())
						&& condition.httpHeaderConfig().values().contains(host));
	}

	/** How one of a service's listener rules is recognised, and the condition it is created with. */
	private record Match(String description, RuleCondition condition, Predicate<RuleCondition> test) {
	}

	private List<Rule> listRules() {
		List<Rule> rules = new ArrayList<>();
		String marker = null;
		do {
			DescribeRulesResponse page = elb.describeRules(DescribeRulesRequest.builder()
					.listenerArn(settings.listenerArn())
					.marker(marker)
					.pageSize(400)
					.build());
			rules.addAll(page.rules());
			marker = page.nextMarker();
		} while (marker != null);
		return rules;
	}

	private int lowestFreePriority() {
		TreeSet<Integer> used = listRules().stream()
				.map(Rule::priority)
				.filter(priority -> priority != null && priority.chars().allMatch(Character::isDigit))
				.map(Integer::valueOf)
				.collect(Collectors.toCollection(TreeSet::new));
		int priority = 1;
		while (used.contains(priority)) {
			priority++;
		}
		return priority;
	}

	private static List<String> hostValues(RuleCondition condition) {
		if (!"host-header".equals(condition.field())) {
			return List.of();
		}
		List<String> values = new ArrayList<>(condition.values());
		if (condition.hostHeaderConfig() != null) {
			values.addAll(condition.hostHeaderConfig().values());
		}
		return values;
	}

	private static String forwardTarget(Rule rule) {
		return rule.actions().stream()
				.filter(action -> action.type() == ActionTypeEnum.FORWARD)
				.map(Action::targetGroupArn)
				.findFirst()
				.orElse(null);
	}

	private static Action forwardTo(String targetGroupArn) {
		return Action.builder().type(ActionTypeEnum.FORWARD).targetGroupArn(targetGroupArn).build();
	}

	private void requireOwnedBy(ServiceSpec spec, String resourceArn, ProviderOperation operation, String resource) {
		Map<String, String> tags = elb.describeTags(DescribeTagsRequest.builder().resourceArns(resourceArn).build())
				.tagDescriptions()
				.stream()
				.flatMap(description -> description.tags().stream())
				.collect(Collectors.toMap(Tag::key, Tag::value, (first, second) -> second));
		if (!EcsComputeProvider.MANAGED_BY.equals(tags.get(EcsComputeProvider.TAG_MANAGED_BY))
				|| !spec.serviceId().toString().equals(tags.get(EcsComputeProvider.TAG_SERVICE))) {
			throw new ProviderFailure(operation,
					resource + " exists but is not managed by the platform for service " + spec.serviceId());
		}
	}

	private static List<Tag> ownerTags(ServiceSpec spec) {
		return List.of(
				Tag.builder().key(EcsComputeProvider.TAG_MANAGED_BY).value(EcsComputeProvider.MANAGED_BY).build(),
				Tag.builder().key(EcsComputeProvider.TAG_TENANT).value(spec.tenantId().toString()).build(),
				Tag.builder().key(EcsComputeProvider.TAG_SERVICE).value(spec.serviceId().toString()).build());
	}
}
