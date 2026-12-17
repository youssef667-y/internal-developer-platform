package com.example.minipaas.provider;

import java.util.UUID;

public record ObservedState(
		UUID serviceId,
		boolean exists,
		boolean healthy,
		int desiredReplicas,
		int runningReplicas,
		TaskDefinitionRef taskDefinition,
		RoutingRef routing) {

	public static ObservedState absent(UUID serviceId) {
		return new ObservedState(serviceId, false, false, 0, 0, null, null);
	}

	public boolean deploymentComplete() {
		return exists && healthy && desiredReplicas == runningReplicas;
	}
}
