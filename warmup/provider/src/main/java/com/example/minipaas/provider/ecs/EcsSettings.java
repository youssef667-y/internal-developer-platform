package com.example.minipaas.provider.ecs;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Shared platform infrastructure the ECS provider deploys into. The values come from the
 * Terraform outputs of the environment (see infra/README.md).
 *
 * @param region           AWS region; blank means the SDK default region chain
 * @param cluster          ECS cluster name
 * @param subnets          subnets for task ENIs
 * @param securityGroups   security groups for task ENIs (the task security group)
 * @param executionRoleArn role ECS uses to pull images and write logs
 * @param logGroup         CloudWatch Logs group for container output
 * @param assignPublicIp   whether tasks get a public IP (required without a NAT gateway, ADR 0006)
 */
public record EcsSettings(
		String region,
		String cluster,
		List<String> subnets,
		List<String> securityGroups,
		String executionRoleArn,
		String logGroup,
		boolean assignPublicIp) {

	public EcsSettings {
		requireText(cluster, "cluster");
		requireText(executionRoleArn, "executionRoleArn");
		requireText(logGroup, "logGroup");
		if (!LOG_GROUP_NAME.matcher(logGroup).matches()) {
			// Caught here, at startup, instead of failing every task definition registration.
			throw new IllegalArgumentException("logGroup '" + logGroup + "' is not a valid CloudWatch Logs group name");
		}
		if (subnets == null || subnets.isEmpty()) {
			throw new IllegalArgumentException("at least one subnet is required");
		}
		if (securityGroups == null || securityGroups.isEmpty()) {
			throw new IllegalArgumentException("at least one security group is required");
		}
		subnets = List.copyOf(subnets);
		securityGroups = List.copyOf(securityGroups);
	}

	private static final Pattern LOG_GROUP_NAME = Pattern.compile("[._/#A-Za-z0-9-]{1,512}");

	boolean hasRegion() {
		return region != null && !region.isBlank();
	}

	private static void requireText(String value, String name) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException(name + " is required");
		}
	}
}
