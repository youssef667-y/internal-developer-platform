package com.example.minipaas.provider.ecs;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The CPU and memory combinations Fargate accepts for Linux tasks. Validating them in the API
 * rejects a bad request immediately instead of letting every reconcile fail against AWS.
 */
public final class FargateTaskSize {

	private static final Map<Integer, List<Range>> SUPPORTED = new TreeMap<>(Map.of(
			256, List.of(new Range(512, 1024, 512), new Range(2048, 2048, 1)),
			512, List.of(new Range(1024, 4096, 1024)),
			1024, List.of(new Range(2048, 8192, 1024)),
			2048, List.of(new Range(4096, 16384, 1024)),
			4096, List.of(new Range(8192, 30720, 1024)),
			8192, List.of(new Range(16384, 61440, 4096)),
			16384, List.of(new Range(32768, 122880, 8192))));

	private FargateTaskSize() {
	}

	public static boolean isSupported(int cpu, int memory) {
		List<Range> ranges = SUPPORTED.get(cpu);
		return ranges != null && ranges.stream().anyMatch(range -> range.contains(memory));
	}

	/**
	 * @throws IllegalArgumentException naming the valid values when the combination is unsupported
	 */
	public static void validate(int cpu, int memory) {
		if (isSupported(cpu, memory)) {
			return;
		}
		List<Range> ranges = SUPPORTED.get(cpu);
		if (ranges == null) {
			throw new IllegalArgumentException("Fargate does not support cpu " + cpu
					+ "; use one of " + SUPPORTED.keySet() + " CPU units");
		}
		throw new IllegalArgumentException("Fargate does not support " + memory + " MiB of memory with cpu "
				+ cpu + "; use " + ranges.stream().map(Range::describe).collect(Collectors.joining(" or ")));
	}

	private record Range(int min, int max, int step) {

		boolean contains(int memory) {
			return memory >= min && memory <= max && (memory - min) % step == 0;
		}

		String describe() {
			return min == max
					? min + " MiB"
					: min + "-" + max + " MiB in steps of " + step;
		}
	}
}
