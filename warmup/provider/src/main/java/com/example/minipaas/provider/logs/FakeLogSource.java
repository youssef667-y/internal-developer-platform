package com.example.minipaas.provider.logs;

import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import com.example.minipaas.provider.ServiceSpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * In-memory logs for local runs and tests. Lines are added with {@link #append}; a service with
 * none gets a single line explaining that the fake provider runs no containers.
 */
public class FakeLogSource implements LogSource {

	private final Map<UUID, List<LogEvent>> events = new HashMap<>();
	private int failuresRemaining;

	@Override
	public synchronized LogPage read(ServiceSpec spec, LogQuery query) {
		if (failuresRemaining > 0) {
			failuresRemaining--;
			throw new ProviderFailure(ProviderOperation.READ_LOGS);
		}
		List<LogEvent> all = events.getOrDefault(spec.serviceId(), List.of(new LogEvent(query.end().minusSeconds(1),
				"[fake provider] " + spec.name() + " runs no real containers, so there are no container logs",
				"fake")));
		int skip = query.nextToken() == null ? 0 : Integer.parseInt(query.nextToken());
		List<LogEvent> matching = all.stream()
				.filter(event -> !event.timestamp().isBefore(query.start()) && event.timestamp().isBefore(query.end()))
				.filter(event -> query.filterPattern() == null
						|| event.message().toLowerCase(Locale.ROOT).contains(query.filterPattern().toLowerCase(Locale.ROOT)))
				.toList();
		List<LogEvent> page = matching.stream().skip(skip).limit(query.limit()).toList();
		int next = skip + page.size();
		return new LogPage(page, next < matching.size() ? String.valueOf(next) : null);
	}

	public synchronized void append(UUID serviceId, Instant timestamp, String message, String taskId) {
		events.computeIfAbsent(serviceId, id -> new ArrayList<>()).add(new LogEvent(timestamp, message, taskId));
	}

	public synchronized void failNext() {
		failuresRemaining++;
	}
}
