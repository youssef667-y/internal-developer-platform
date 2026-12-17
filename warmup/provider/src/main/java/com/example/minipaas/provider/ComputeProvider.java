package com.example.minipaas.provider;

import com.example.minipaas.domain.Revision;

/**
 * Everything the reconciler does to the outside world. Every operation is idempotent: calling
 * it again with the same arguments changes nothing once the first call has taken effect.
 */
public interface ComputeProvider {

	/**
	 * Finds the task definition registered for {@code revision}, or registers it.
	 */
	TaskDefinitionRef ensureTaskDefinition(ServiceSpec spec, Revision revision);

	RoutingRef ensureRouting(ServiceSpec spec);

	/**
	 * Creates the service, or updates it to run {@code taskDefinition} with {@code replicas}.
	 */
	void ensureService(ServiceSpec spec, TaskDefinitionRef taskDefinition, RoutingRef routing, int replicas);

	/**
	 * Reports the service's state relative to {@code expected}, the task definition it should run.
	 * Never changes anything.
	 */
	ObservedState observe(ServiceSpec spec, TaskDefinitionRef expected);

	/**
	 * Tears the service down, one step per call where AWS needs time in between.
	 *
	 * @return true once nothing of the service is left; false to be called again later
	 */
	boolean deleteService(ServiceSpec spec);
}
