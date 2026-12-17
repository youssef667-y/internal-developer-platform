package com.example.minipaas.reconciler;

import java.time.Duration;

/**
 * Capped exponential backoff: {@code base * 2^(attempt - 1)}, never more than {@code max}.
 */
public record Backoff(Duration base, Duration max) {

	private static final int MAX_EXPONENT = 30;

	public Backoff {
		if (base == null || max == null || base.isNegative() || base.isZero() || max.compareTo(base) < 0) {
			throw new IllegalArgumentException("base must be positive and max must be at least base");
		}
	}

	/**
	 * Delay before retrying after the given consecutive failure, counted from 1.
	 */
	public Duration delayFor(int attempt) {
		if (attempt < 1) {
			throw new IllegalArgumentException("attempt must be at least 1");
		}
		Duration delay = base.multipliedBy(1L << Math.min(attempt - 1, MAX_EXPONENT));
		return delay.compareTo(max) > 0 ? max : delay;
	}
}
