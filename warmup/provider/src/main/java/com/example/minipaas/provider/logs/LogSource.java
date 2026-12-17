package com.example.minipaas.provider.logs;

import com.example.minipaas.provider.ServiceSpec;
import java.time.Instant;
import java.util.List;

/**
 * Reads what a service's containers wrote to stdout and stderr. Read-only, and called by the API
 * directly: logs are observed state, not desired state, so there is nothing for the reconciler to
 * do. Failures are reported as {@link com.example.minipaas.provider.ProviderFailure}.
 */
public interface LogSource {

	LogPage read(ServiceSpec spec, LogQuery query);

	/**
	 * @param start         earliest event, inclusive
	 * @param end           latest event, exclusive
	 * @param limit         at most this many events
	 * @param nextToken     continues an earlier read; null for the first page
	 * @param filterPattern a CloudWatch Logs filter pattern, such as {@code ERROR}; null for all
	 */
	record LogQuery(Instant start, Instant end, int limit, String nextToken, String filterPattern) {
	}

	/**
	 * Events oldest first, and a token for the next page, or null when there is none.
	 */
	record LogPage(List<LogEvent> events, String nextToken) {
	}

	/**
	 * @param taskId the ECS task that wrote the line, so lines of different tasks can be told apart
	 */
	record LogEvent(Instant timestamp, String message, String taskId) {
	}
}
