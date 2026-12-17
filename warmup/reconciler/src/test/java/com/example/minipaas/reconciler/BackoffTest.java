package com.example.minipaas.reconciler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class BackoffTest {

	private final Backoff backoff = new Backoff(Duration.ofSeconds(5), Duration.ofMinutes(5));

	@Test
	void doublesTheDelayForEachConsecutiveFailure() {
		assertThat(backoff.delayFor(1)).isEqualTo(Duration.ofSeconds(5));
		assertThat(backoff.delayFor(2)).isEqualTo(Duration.ofSeconds(10));
		assertThat(backoff.delayFor(3)).isEqualTo(Duration.ofSeconds(20));
		assertThat(backoff.delayFor(6)).isEqualTo(Duration.ofSeconds(160));
	}

	@Test
	void capsTheDelayAtTheMaximum() {
		assertThat(backoff.delayFor(7)).isEqualTo(Duration.ofMinutes(5));
		assertThat(backoff.delayFor(Integer.MAX_VALUE)).isEqualTo(Duration.ofMinutes(5));
	}

	@Test
	void rejectsAttemptsBelowOne() {
		assertThatThrownBy(() -> backoff.delayFor(0)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void rejectsInvalidBounds() {
		assertThatThrownBy(() -> new Backoff(Duration.ZERO, Duration.ofMinutes(5)))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new Backoff(Duration.ofMinutes(5), Duration.ofSeconds(5)))
				.isInstanceOf(IllegalArgumentException.class);
	}
}
