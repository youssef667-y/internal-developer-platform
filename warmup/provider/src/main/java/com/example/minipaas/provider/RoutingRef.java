package com.example.minipaas.provider;

import java.util.UUID;

/**
 * Where a service receives traffic: its target group and listener rule. A service that is not
 * behind the load balancer has neither (see {@link #unrouted(UUID)}).
 */
public record RoutingRef(String targetGroupArn, String listenerRuleArn, UUID serviceId) {

	public RoutingRef {
		if (serviceId == null) {
			throw new IllegalArgumentException("serviceId is required");
		}
		if ((targetGroupArn == null) != (listenerRuleArn == null)) {
			throw new IllegalArgumentException("target group and listener rule must be set together");
		}
		if (targetGroupArn != null && (targetGroupArn.isBlank() || listenerRuleArn.isBlank())) {
			throw new IllegalArgumentException("routing references must not be blank");
		}
	}

	/**
	 * A service without load balancer routing. Used until ALB routing exists (Phase 1, Day 6),
	 * and later for workers.
	 */
	public static RoutingRef unrouted(UUID serviceId) {
		return new RoutingRef(null, null, serviceId);
	}

	public boolean routed() {
		return targetGroupArn != null;
	}
}
