package com.example.minipaas.provider;

import com.example.minipaas.domain.Revision;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public class FakeComputeProvider implements ComputeProvider {

	private final Map<UUID, TaskDefinitionRef> taskDefinitions = new HashMap<>();
	private final Map<UUID, RoutingRef> routings = new HashMap<>();
	private final Map<UUID, ObservedState> services = new HashMap<>();
	private final Map<ProviderOperation, Integer> failuresRemaining = new EnumMap<>(ProviderOperation.class);
	private final Map<ProviderOperation, Runnable> interceptors = new EnumMap<>(ProviderOperation.class);

	@Override
	public synchronized TaskDefinitionRef ensureTaskDefinition(ServiceSpec spec, Revision revision) {
		runInterceptor(ProviderOperation.ENSURE_TASK_DEFINITION);
		failIfConfigured(ProviderOperation.ENSURE_TASK_DEFINITION);
		TaskDefinitionRef existing = taskDefinitions.get(spec.serviceId());
		if (existing != null && existing.revision().equals(revision.getId().toString())) {
			return existing;
		}
		TaskDefinitionRef created = new TaskDefinitionRef(
				"mini-paas-" + spec.serviceId(),
				revision.getId().toString(),
				spec.serviceId());
		taskDefinitions.put(spec.serviceId(), created);
		return created;
	}

	@Override
	public synchronized RoutingRef ensureRouting(ServiceSpec spec) {
		runInterceptor(ProviderOperation.ENSURE_ROUTING);
		failIfConfigured(ProviderOperation.ENSURE_ROUTING);
		return routings.computeIfAbsent(spec.serviceId(), serviceId -> new RoutingRef(
				"fake:target-group:" + serviceId,
				"fake:listener-rule:" + serviceId,
				serviceId,
				"http://" + spec.name() + ".fake.local"));
	}

	@Override
	public synchronized void ensureService(
			ServiceSpec spec,
			TaskDefinitionRef taskDefinition,
			RoutingRef routing,
			int replicas) {
		runInterceptor(ProviderOperation.ENSURE_SERVICE);
		failIfConfigured(ProviderOperation.ENSURE_SERVICE);
		if (replicas < 1) {
			throw new IllegalArgumentException("replicas must be positive");
		}
		if (!spec.serviceId().equals(taskDefinition.serviceId())
				|| !spec.serviceId().equals(routing.serviceId())) {
			throw new IllegalArgumentException("provider references must belong to the service");
		}
		services.put(spec.serviceId(), new ObservedState(
				spec.serviceId(), true, true, replicas, replicas, taskDefinition, routing));
	}

	@Override
	public synchronized ObservedState observe(ServiceSpec spec) {
		runInterceptor(ProviderOperation.OBSERVE);
		failIfConfigured(ProviderOperation.OBSERVE);
		return services.getOrDefault(spec.serviceId(), ObservedState.absent(spec.serviceId()));
	}

	@Override
	public synchronized void deleteService(ServiceSpec spec) {
		runInterceptor(ProviderOperation.DELETE_SERVICE);
		failIfConfigured(ProviderOperation.DELETE_SERVICE);
		services.remove(spec.serviceId());
		taskDefinitions.remove(spec.serviceId());
		routings.remove(spec.serviceId());
	}

	public synchronized void failNext(ProviderOperation operation) {
		failuresRemaining.merge(operation, 1, Integer::sum);
	}

	public synchronized void failAlways(ProviderOperation operation) {
		failuresRemaining.put(operation, -1);
	}

	/**
	 * Runs {@code action} once, at the start of the next call to {@code operation}. Tests use it
	 * to change the world while a reconcile is in flight. The action must not call this provider.
	 */
	public synchronized void interceptNext(ProviderOperation operation, Runnable action) {
		interceptors.put(operation, action);
	}

	/**
	 * Clears injected failures and pending interceptors.
	 */
	public synchronized void clearFailures() {
		failuresRemaining.clear();
		interceptors.clear();
	}

	private void runInterceptor(ProviderOperation operation) {
		Runnable action = interceptors.remove(operation);
		if (action != null) {
			action.run();
		}
	}

	private void failIfConfigured(ProviderOperation operation) {
		Integer remaining = failuresRemaining.get(operation);
		if (remaining == null) {
			return;
		}
		if (remaining > 0) {
			failuresRemaining.put(operation, remaining - 1);
		}
		if (remaining != 0) {
			throw new ProviderFailure(operation);
		}
	}
}
