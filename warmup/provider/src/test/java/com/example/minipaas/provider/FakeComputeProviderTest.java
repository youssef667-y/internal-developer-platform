package com.example.minipaas.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.Service;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FakeComputeProviderTest {

	private static final UUID TENANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
	private FakeComputeProvider provider;
	private ServiceSpec spec;
	private Revision revision;

	@BeforeEach
	void setUp() {
		provider = new FakeComputeProvider();
		Service service = new Service(TENANT_ID, "demo", 2);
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
	void observesHealthyServiceAfterEnsuringIt() {
		TaskDefinitionRef taskDefinition = provider.ensureTaskDefinition(spec, revision);
		RoutingRef routing = provider.ensureRouting(spec);

		provider.ensureService(spec, taskDefinition, routing, 2);

		ObservedState observed = provider.observe(spec);
		assertThat(observed.deploymentComplete()).isTrue();
		assertThat(observed.runningReplicas()).isEqualTo(2);
	}

	@Test
	void reportsAbsentServiceBeforeProvisioning() {
		ObservedState observed = provider.observe(spec);

		assertThat(observed.exists()).isFalse();
		assertThat(observed.deploymentComplete()).isFalse();
	}

	@Test
	void deletesAllServiceState() {
		TaskDefinitionRef taskDefinition = provider.ensureTaskDefinition(spec, revision);
		RoutingRef routing = provider.ensureRouting(spec);
		provider.ensureService(spec, taskDefinition, routing, 1);

		provider.deleteService(spec);

		assertThat(provider.observe(spec).exists()).isFalse();
	}

	@Test
	void injectsOneFailureThenRecovers() {
		provider.failNext(ProviderOperation.ENSURE_SERVICE);
		TaskDefinitionRef taskDefinition = provider.ensureTaskDefinition(spec, revision);
		RoutingRef routing = provider.ensureRouting(spec);

		assertThatThrownBy(() -> provider.ensureService(spec, taskDefinition, routing, 1))
				.isInstanceOf(ProviderFailure.class);

		provider.ensureService(spec, taskDefinition, routing, 1);
		assertThat(provider.observe(spec).deploymentComplete()).isTrue();
	}

	@Test
	void injectsPersistentFailureUntilCleared() {
		provider.failAlways(ProviderOperation.OBSERVE);

		assertThatThrownBy(() -> provider.observe(spec))
				.isInstanceOf(ProviderFailure.class);

		provider.clearFailures();
		assertThat(provider.observe(spec).exists()).isFalse();
	}

	@Test
	void runsInterceptorOnceBeforeTheOperation() {
		java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
		provider.interceptNext(ProviderOperation.OBSERVE, runs::incrementAndGet);

		provider.observe(spec);
		provider.observe(spec);

		assertThat(runs.get()).isEqualTo(1);
	}

	@Test
	void clearFailuresAlsoDropsPendingInterceptors() {
		java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
		provider.interceptNext(ProviderOperation.OBSERVE, runs::incrementAndGet);

		provider.clearFailures();
		provider.observe(spec);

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
