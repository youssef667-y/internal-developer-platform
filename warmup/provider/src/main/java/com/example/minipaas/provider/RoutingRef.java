package com.example.minipaas.provider;

import java.util.UUID;

/**
 * Where a service receives traffic: its target group, listener rule and public URL. A service
 * that is not behind the load balancer has none of them (see {@link #unrouted(UUID)}).
 */
public record RoutingRef(String targetGroupArn, String listenerRuleArn, UUID serviceId, String url) {

	public RoutingRef {
		if (serviceId == null) {
			throw new IllegalArgumentException("serviceId is required");
		}
		boolean anySet = targetGroupArn != null || listenerRuleArn != null || url != null;
		boolean allSet = targetGroupArn != null && listenerRuleArn != null && url != null;
		if (anySet && !allSet) {
			throw new IllegalArgumentException("target group, listener rule and url must be set together");
		}
		if (allSet && (targetGroupArn.isBlank() || listenerRuleArn.isBlank() || url.isBlank())) {
			throw new IllegalArgumentException("routing references must not be blank");
		}
	}

	/**
	 * A service without load balancer routing, such as a future worker.
	 */
	public static RoutingRef unrouted(UUID serviceId) {
		return new RoutingRef(null, null, serviceId, null);
	}

	public boolean routed() {
		return targetGroupArn != null;
	}
}
