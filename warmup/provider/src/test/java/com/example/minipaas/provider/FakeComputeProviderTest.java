package com.example.minipaas.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.Service;
import com.example.minipaas.provider.ObservedState.Rollout;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FakeComputeProviderTest {

	private static final UUID TENANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
	private FakeComputeProvider provider;
	private Service service;
	private ServiceSpec spec;
	private Revision revision;

	@BeforeEach
	void setUp() {
		provider = new FakeComputeProvider();
		service = new Service(TENANT_ID, "demo", 2);
		revision = new Revision(service, 1, "nginx:1.27", 256, 512, 8080, "/", Map.of());
		spec = new ServiceSpec(service.getId(), TENANT_ID, service.getName(), revision.getPort(),
				revision.getHealthCheckPath());
	}

	@Test
	void ensuresTaskDefinitionAndRoutingIdempotently() {
		TaskDefinitionRef firstTaskDefinition = provider.ensureTaskDefinition(spec, revision);
		TaskDefinitionRef secondTaskDefinition = provider.ensureTaskDefinition(spec, revision);
		RoutingRef firstRouting = provider.ensureRouting(spec);
		RoutingRef secondRouting = provider.ensureRouting(spec);

		assertThat(secondTaskDefinition).isEqualTo(firstTaskDefinition);
		assertThat(secondRouting).isEqualTo(firstRouting);
	}

	@Test
	void observesCompletedRolloutAfterEnsuringIt() {
		TaskDefinitionRef taskDefinition = provider.ensureTaskDefinition(spec, revision);
		RoutingRef routing = provider.ensureRouting(spec);

		provider.ensureService(spec, taskDefinition, routing, 2);

		ObservedState observed = provider.observe(spec, taskDefinition);
		assertThat(observed.rollout()).isEqualTo(Rollout.COMPLETED);
		assertThat(observed.runningReplicas()).isEqualTo(2);
	}

	@Test
	void reportsAbsentServiceBeforeProvisioning() {
		ObservedState observed = provider.observe(spec, provider.ensureTaskDefinition(spec, revision));

		assertThat(observed.exists()).isFalse();
		assertThat(observed.rollout()).isEqualTo(Rollout.ABSENT);
	}

	@Test
	void rolloutTakesTheConfiguredNumberOfObservations() {
		provider.setRolloutObserves(2);
		TaskDefinitionRef taskDefinition = provider.ensureTaskDefinition(spec, revision);
		provider.ensureService(spec, taskDefinition, provider.ensureRouting(spec), 1);

		assertThat(provider.observe(spec, taskDefinition).rollout()).isEqualTo(Rollout.IN_PROGRESS);
		assertThat(provider.observe(spec, taskDefinition).rollout()).isEqualTo(Rollout.IN_PROGRESS);
		assertThat(provider.observe(spec, taskDefinition).rollout()).isEqualTo(Rollout.COMPLETED);
	}

	@Test
	void failedRolloutRollsBackToTheLastCompletedTaskDefinition() {
		TaskDefinitionRef good = provider.ensureTaskDefinition(spec, revision);
		RoutingRef routing = provider.ensureRouting(spec);
		provider.ensureService(spec, good, routing, 1);
		provider.observe(spec, good);
		Revision broken = new Revision(service, 2, "nginx:does-not-exist", 256, 512, 8080, "/", Map.of());
		TaskDefinitionRef bad = provider.ensureTaskDefinition(spec, broken);

		provider.failNextRollout("tasks failed to start");
		provider.ensureService(spec, bad, routing, 1);

		ObservedState observed = provider.observe(spec, bad);
		assertThat(observed.rollout()).isEqualTo(Rollout.FAILED);
		assertThat(observed.message()).isEqualTo("tasks failed to start");
		assertThat(observed.taskDefinition()).isEqualTo(good);
		assertThat(provider.observe(spec, good).rollout()).isEqualTo(Rollout.COMPLETED);

		provider.forgetFailedRollouts();
		assertThat(provider.observe(spec, bad).rollout()).isEqualTo(Rollout.OTHER_REVISION);
	}

	@Test
	void imagesWithTheFailingTagFailWhileTheLastCompletedRevisionKeepsServing() {
		provider.setFailingImageTag("broken");
		RoutingRef routing = provider.ensureRouting(spec);
		TaskDefinitionRef good = provider.ensureTaskDefinition(spec, revision);
		provider.ensureService(spec, good, routing, 2);
		assertThat(provider.observe(spec, good).rollout()).isEqualTo(Rollout.COMPLETED);

		Revision broken = new Revision(service, 2, "nginx:broken", 256, 512, 8080, "/", Map.of());
		TaskDefinitionRef brokenTaskDefinition = provider.ensureTaskDefinition(spec, broken);
		provider.ensureService(spec, brokenTaskDefinition, routing, 2);

		ObservedState observed = provider.observe(spec, brokenTaskDefinition);
		assertThat(observed.rollout()).isEqualTo(Rollout.FAILED);
		assertThat(observed.message()).contains("tasks failed to start");
		assertThat(observed.runningReplicas()).isEqualTo(2);
		assertThat(provider.runningRevision(service.getId())).isEqualTo(revision.getId().toString());
	}

	@Test
	void aFailingImageFailsOnlyAfterTheConfiguredObservations() {
		provider.setFailingImageTag("broken");
		provider.setRolloutObserves(2);
		Revision broken = new Revision(service, 1, "registry.example.com/app:broken", 256, 512, 8080, "/",
				Map.of());
		TaskDefinitionRef taskDefinition = provider.ensureTaskDefinition(spec, broken);
		provider.ensureService(spec, taskDefinition, provider.ensureRouting(spec), 1);

		assertThat(provider.observe(spec, taskDefinition).rollout()).isEqualTo(Rollout.IN_PROGRESS);
		assertThat(provider.observe(spec, taskDefinition).rollout()).isEqualTo(Rollout.IN_PROGRESS);
		assertThat(provider.observe(spec, taskDefinition).rollout()).isEqualTo(Rollout.FAILED);
	}

	@Test
	void otherTagsOfTheSameImageAreNotAffected() {
		provider.setFailingImageTag("broken");
		Revision tagged = new Revision(service, 1, "nginx:broken-but-not-quite", 256, 512, 8080, "/", Map.of());
		TaskDefinitionRef taskDefinition = provider.ensureTaskDefinition(spec, tagged);
		provider.ensureService(spec, taskDefinition, provider.ensureRouting(spec), 1);

		assertThat(provider.observe(spec, taskDefinition).rollout()).isEqualTo(Rollout.COMPLETED);
	}

	@Test
	void findsTaskDefinitionsOfEarlierRevisions() {
		TaskDefinitionRef first = provider.ensureTaskDefinition(spec, revision);
		provider.ensureTaskDefinition(spec, new Revision(service, 2, "nginx:1.28", 256, 512, 8080, "/", Map.of()));

		assertThat(provider.ensureTaskDefinition(spec, revision)).isEqualTo(first);
	}

	@Test
	void deletesAllServiceState() {
		TaskDefinitionRef taskDefinition = provider.ensureTaskDefinition(spec, revision);
		RoutingRef routing = provider.ensureRouting(spec);
		provider.ensureService(spec, taskDefinition, routing, 1);

		assertThat(provider.deleteService(spec)).isTrue();

		assertThat(provider.observe(spec, taskDefinition).exists()).isFalse();
		assertThat(provider.hasRouting(spec.serviceId())).isFalse();
	}

	@Test
	void teardownTakesTheConfiguredNumberOfCalls() {
		TaskDefinitionRef taskDefinition = provider.ensureTaskDefinition(spec, revision);
		RoutingRef routing = provider.ensureRouting(spec);
		provider.ensureService(spec, taskDefinition, routing, 1);
		provider.setDeletionSteps(1);

		assertThat(provider.deleteService(spec)).isFalse();
		assertThat(provider.observe(spec, taskDefinition).exists()).isFalse();
		assertThat(provider.hasRouting(spec.serviceId())).isTrue();
		assertThat(provider.deleteService(spec)).isTrue();
		assertThat(provider.hasRouting(spec.serviceId())).isFalse();
	}

	@Test
	void injectsOneFailureThenRecovers() {
		provider.failNext(ProviderOperation.ENSURE_SERVICE);
		TaskDefinitionRef taskDefinition = provider.ensureTaskDefinition(spec, revision);
		RoutingRef routing = provider.ensureRouting(spec);

		assertThatThrownBy(() -> provider.ensureService(spec, taskDefinition, routing, 1))
				.isInstanceOf(ProviderFailure.class);

		provider.ensureService(spec, taskDefinition, routing, 1);
		assertThat(provider.observe(spec, taskDefinition).rollout()).isEqualTo(Rollout.COMPLETED);
	}

	@Test
	void injectsPersistentFailureUntilCleared() {
		provider.failAlways(ProviderOperation.OBSERVE);

		TaskDefinitionRef taskDefinition = provider.ensureTaskDefinition(spec, revision);
		assertThatThrownBy(() -> provider.observe(spec, taskDefinition))
				.isInstanceOf(ProviderFailure.class);

		provider.clearFailures();
		assertThat(provider.observe(spec, taskDefinition).exists()).isFalse();
	}

	@Test
	void runsInterceptorOnceBeforeTheOperation() {
		java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
		provider.interceptNext(ProviderOperation.OBSERVE, runs::incrementAndGet);
		TaskDefinitionRef taskDefinition = provider.ensureTaskDefinition(spec, revision);

		provider.observe(spec, taskDefinition);
		provider.observe(spec, taskDefinition);

		assertThat(runs.get()).isEqualTo(1);
	}

	@Test
	void clearFailuresAlsoDropsPendingInterceptors() {
		java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
		provider.interceptNext(ProviderOperation.OBSERVE, runs::incrementAndGet);

		provider.clearFailures();
		provider.observe(spec, provider.ensureTaskDefinition(spec, revision));

		assertThat(runs.get()).isZero();
	}

	@Test
	void rejectsReferencesBelongingToAnotherService() {
		Service otherService = new Service(TENANT_ID, "other", 1);
		Revision otherRevision = new Revision(otherService, 1, "nginx:1.27", 256, 512, 8080, "/", Map.of());
		TaskDefinitionRef otherTaskDefinition = provider.ensureTaskDefinition(
				new ServiceSpec(otherService.getId(), TENANT_ID, otherService.getName(), 8080, "/"),
				otherRevision);
		RoutingRef routing = provider.ensureRouting(spec);

		assertThatThrownBy(() -> provider.ensureService(spec, otherTaskDefinition, routing, 1))
				.isInstanceOf(IllegalArgumentException.class);
	}
}
