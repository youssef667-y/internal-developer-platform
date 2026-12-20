package com.example.minipaas.provider;

import com.example.minipaas.domain.Revision;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * In-memory provider for local runs and tests. It models what matters to the reconciler about
 * ECS: rollouts that take time, a circuit breaker that rolls a failed rollout back to the last
 * completed task definition, services deleted behind the platform's back, and teardowns that
 * need several calls. By default every rollout and teardown completes at once.
 *
 * <p>For local demos, {@code provider.fake.rollout-observations} makes rollouts take time and
 * {@code provider.fake.failing-image-tag} makes images with that tag fail like containers that
 * crash at start.
 */
public class FakeComputeProvider implements ComputeProvider {

	private final Map<UUID, Map<String, TaskDefinitionRef>> taskDefinitions = new HashMap<>();
	private final Map<UUID, RoutingRef> routings = new HashMap<>();
	private final Map<UUID, FakeService> services = new HashMap<>();
	private final Map<UUID, Integer> deletionCalls = new HashMap<>();
	private final Map<ProviderOperation, Integer> failuresRemaining = new EnumMap<>(ProviderOperation.class);
	private final Map<ProviderOperation, Runnable> interceptors = new EnumMap<>(ProviderOperation.class);
	private final Map<TaskDefinitionRef, String> images = new HashMap<>();
	private int rolloutObserves;
	private String nextRolloutFailure;
	private String failingImageTag;
	private int deletionSteps;

	@Override
	public synchronized TaskDefinitionRef ensureTaskDefinition(ServiceSpec spec, Revision revision) {
		runInterceptor(ProviderOperation.ENSURE_TASK_DEFINITION);
		failIfConfigured(ProviderOperation.ENSURE_TASK_DEFINITION);
		TaskDefinitionRef taskDefinition = taskDefinitions
				.computeIfAbsent(spec.serviceId(), serviceId -> new HashMap<>())
				.computeIfAbsent(revision.getId().toString(), revisionId ->
						new TaskDefinitionRef("mini-paas-" + spec.serviceId(), revisionId, spec.serviceId()));
		images.put(taskDefinition, revision.getImage());
		return taskDefinition;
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

		FakeService service = services.computeIfAbsent(spec.serviceId(), serviceId -> new FakeService());
		service.replicas = replicas;
		service.addons = spec.addons();
		if (taskDefinition.equals(service.current)) {
			return;
		}

		service.rollouts++;
		service.failed = null;
		service.failureReason = null;
		String failure = nextRolloutFailure != null ? nextRolloutFailure : imageFailure(taskDefinition);
		if (failure != null) {
			// Like the ECS circuit breaker with rollback: back to the last completed task definition,
			// which keeps serving while the rollout tries and fails.
			service.failed = taskDefinition;
			service.failureReason = failure;
			nextRolloutFailure = null;
			service.current = service.lastCompleted != null ? service.lastCompleted : taskDefinition;
			service.observesUntilComplete = 0;
			service.observesUntilFailed = rolloutObserves;
			return;
		}
		service.current = taskDefinition;
		service.observesUntilComplete = rolloutObserves;
	}

	@Override
	public synchronized ObservedState observe(ServiceSpec spec, TaskDefinitionRef expected) {
		runInterceptor(ProviderOperation.OBSERVE);
		failIfConfigured(ProviderOperation.OBSERVE);
		FakeService service = services.get(spec.serviceId());
		if (service == null) {
			return ObservedState.absent(spec.serviceId());
		}
		if (expected.equals(service.failed)) {
			if (service.observesUntilFailed > 0) {
				service.observesUntilFailed--;
				int serving = service.failed.equals(service.current) ? 0 : service.replicas;
				return new ObservedState(spec.serviceId(), ObservedState.Rollout.IN_PROGRESS, "rollout in progress",
						service.replicas, serving, service.current);
			}
			return new ObservedState(spec.serviceId(), ObservedState.Rollout.FAILED, service.failureReason,
					service.replicas, service.failed.equals(service.current) ? 0 : service.replicas, service.current);
		}
		if (!expected.equals(service.current)) {
			return new ObservedState(spec.serviceId(), ObservedState.Rollout.OTHER_REVISION,
					"service runs " + service.current.revision(), service.replicas, service.replicas, service.current);
		}
		if (service.observesUntilComplete > 0) {
			service.observesUntilComplete--;
			return new ObservedState(spec.serviceId(), ObservedState.Rollout.IN_PROGRESS, "rollout in progress",
					service.replicas, 0, service.current);
		}
		service.lastCompleted = service.current;
		return new ObservedState(spec.serviceId(), ObservedState.Rollout.COMPLETED, null,
				service.replicas, service.replicas, service.current);
	}

	@Override
	public synchronized boolean deleteService(ServiceSpec spec) {
		runInterceptor(ProviderOperation.DELETE_SERVICE);
		failIfConfigured(ProviderOperation.DELETE_SERVICE);
		// The service stops at once; what is left needs the configured number of further calls.
		services.remove(spec.serviceId());
		int calls = deletionCalls.merge(spec.serviceId(), 1, Integer::sum);
		if (calls <= deletionSteps) {
			return false;
		}
		deletionCalls.remove(spec.serviceId());
		taskDefinitions.remove(spec.serviceId());
		images.keySet().removeIf(taskDefinition -> taskDefinition.serviceId().equals(spec.serviceId()));
		routings.remove(spec.serviceId());
		return true;
	}

	/**
	 * Makes every following rollout report {@code IN_PROGRESS} for {@code observes} observations
	 * before it completes.
	 */
	public synchronized void setRolloutObserves(int observes) {
		this.rolloutObserves = observes;
	}

	/**
	 * Makes every rollout of an image with this tag fail, as if its containers crashed at start;
	 * {@code null} turns it off. With {@link #setRolloutObserves(int)} the failure, like the circuit
	 * breaker's, comes only after the rollout has been tried for a while.
	 */
	public synchronized void setFailingImageTag(String tag) {
		this.failingImageTag = tag == null || tag.isBlank() ? null : tag;
	}

	/**
	 * Makes the next rollout fail, as if the circuit breaker tripped, and roll back to the last
	 * completed task definition.
	 */
	public synchronized void failNextRollout(String reason) {
		this.nextRolloutFailure = reason;
	}

	/**
	 * Fails the rollout under way, as if the circuit breaker tripped after the reconciler pushed
	 * it, and rolls back to the last completed task definition.
	 */
	public synchronized void rollBack(UUID serviceId, String reason) {
		FakeService service = services.get(serviceId);
		if (service == null || service.lastCompleted == null) {
			throw new IllegalStateException("nothing to roll back to");
		}
		service.failed = service.current;
		service.failureReason = reason;
		service.current = service.lastCompleted;
		service.observesUntilComplete = 0;
	}

	/**
	 * Forgets failed rollouts, as ECS does once the failed deployment has drained.
	 */
	public synchronized void forgetFailedRollouts() {
		services.values().forEach(service -> {
			service.failed = null;
			service.failureReason = null;
		});
	}

	/**
	 * Deletes the service behind the platform's back, keeping its task definitions and routing.
	 */
	public synchronized void deleteExternally(UUID serviceId) {
		services.remove(serviceId);
	}

	/**
	 * Makes each teardown return false this many times before it completes.
	 */
	public synchronized void setDeletionSteps(int steps) {
		this.deletionSteps = steps;
	}

	/**
	 * How many rollouts {@link #ensureService} started for the service.
	 */
	public synchronized int rollouts(UUID serviceId) {
		FakeService service = services.get(serviceId);
		return service == null ? 0 : service.rollouts;
	}

	/**
	 * The revision id of the task definition the service runs, or null if it does not exist.
	 */
	public synchronized String runningRevision(UUID serviceId) {
		FakeService service = services.get(serviceId);
		return service == null ? null : service.current.revision();
	}

	/** The add-ons wired into the service by the last {@link #ensureService}. */
	public synchronized List<AddonBinding> addonsOf(UUID serviceId) {
		FakeService service = services.get(serviceId);
		return service == null ? List.of() : service.addons;
	}

	public synchronized boolean hasRouting(UUID serviceId) {
		return routings.containsKey(serviceId);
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
	 * Clears injected failures, pending interceptors and simulation settings. Existing services
	 * are kept.
	 */
	public synchronized void clearFailures() {
		failuresRemaining.clear();
		interceptors.clear();
		rolloutObserves = 0;
		nextRolloutFailure = null;
		failingImageTag = null;
		deletionSteps = 0;
		deletionCalls.clear();
	}

	private String imageFailure(TaskDefinitionRef taskDefinition) {
		String image = images.get(taskDefinition);
		if (failingImageTag == null || image == null || !image.endsWith(":" + failingImageTag)) {
			return null;
		}
		return "deployment failed: tasks failed to start (the fake provider crashes images tagged :"
				+ failingImageTag + ")";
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

	private static final class FakeService {
		private TaskDefinitionRef current;
		private TaskDefinitionRef lastCompleted;
		private TaskDefinitionRef failed;
		private String failureReason;
		private int replicas;
		private int observesUntilComplete;
		private int observesUntilFailed;
		private int rollouts;
		private List<AddonBinding> addons = List.of();
	}
}
