package com.example.minipaas.provider;

import java.util.UUID;

public record RoutingRef(String targetGroupArn, String listenerRuleArn, UUID serviceId) {
	public RoutingRef {
		if (targetGroupArn == null || targetGroupArn.isBlank()
				|| listenerRuleArn == null || listenerRuleArn.isBlank()
				|| serviceId == null) {
			throw new IllegalArgumentException("routing references are required");
		}
	}
}
