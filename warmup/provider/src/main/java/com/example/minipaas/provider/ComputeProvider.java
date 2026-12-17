package com.example.minipaas.provider;

import com.example.minipaas.domain.Revision;

public interface ComputeProvider {
	TaskDefinitionRef ensureTaskDefinition(ServiceSpec spec, Revision revision);

	RoutingRef ensureRouting(ServiceSpec spec);

	void ensureService(ServiceSpec spec, TaskDefinitionRef taskDefinition, RoutingRef routing, int replicas);

	ObservedState observe(ServiceSpec spec);

	void deleteService(ServiceSpec spec);
}
