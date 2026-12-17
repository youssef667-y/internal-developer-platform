package com.example.minipaas.provider;

import java.util.UUID;

/**
 * What the provider reports about a service, relative to the task definition the reconciler
 * expects to be running.
 *
 * @param rollout         where the rollout of the expected task definition stands
 * @param message         the provider's explanation, for example the circuit breaker reason
 * @param taskDefinition  the task definition the service currently runs, if any
 */
public record ObservedState(
		UUID serviceId,
		Rollout rollout,
		String message,
		int desiredReplicas,
		int runningReplicas,
		TaskDefinitionRef taskDefinition) {

	public enum Rollout {
		/** The service does not exist, for example after someone deleted it by hand. */
		ABSENT,
		/** The expected task definition is being rolled out. */
		IN_PROGRESS,
		/** The expected task definition is running and the rollout finished. */
		COMPLETED,
		/** The rollout of the expected task definition failed, for example the circuit breaker tripped. */
		FAILED,
		/**
		 * The service runs another task definition, for example after the provider rolled a
		 * failed rollout back, or because nobody has deployed the expected one yet.
		 */
		OTHER_REVISION
	}

	public ObservedState {
		if (serviceId == null || rollout == null) {
			throw new IllegalArgumentException("serviceId and rollout are required");
		}
		if (desiredReplicas < 0 || runningReplicas < 0) {
			throw new IllegalArgumentException("replica counts must not be negative");
		}
	}

	public static ObservedState absent(UUID serviceId) {
		return new ObservedState(serviceId, Rollout.ABSENT, null, 0, 0, null);
	}

	public boolean exists() {
		return rollout != Rollout.ABSENT;
	}
}
