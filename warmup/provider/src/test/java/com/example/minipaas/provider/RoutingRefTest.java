package com.example.minipaas.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class RoutingRefTest {

	private final UUID serviceId = UUID.randomUUID();

	@Test
	void routedWhenTargetGroupAndRuleAreSet() {
		assertThat(new RoutingRef("tg", "rule", serviceId).routed()).isTrue();
	}

	@Test
	void unroutedHasNeitherReference() {
		RoutingRef unrouted = RoutingRef.unrouted(serviceId);

		assertThat(unrouted.routed()).isFalse();
		assertThat(unrouted.serviceId()).isEqualTo(serviceId);
	}

	@Test
	void rejectsHalfConfiguredOrBlankRouting() {
		assertThatThrownBy(() -> new RoutingRef("tg", null, serviceId)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new RoutingRef(null, "rule", serviceId)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new RoutingRef(" ", "rule", serviceId)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new RoutingRef("tg", "rule", null)).isInstanceOf(IllegalArgumentException.class);
	}
}
