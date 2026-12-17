package com.example.minipaas.service;

import com.example.minipaas.provider.logs.LogSource.LogEvent;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Log lines between {@code start} and {@code end}, oldest first. When {@code nextToken} is set,
 * more lines match: pass it back to read them.
 */
public record LogsResponse(UUID serviceId, Instant start, Instant end, List<Line> lines, String nextToken) {

	public record Line(Instant timestamp, String message, String taskId) {

		static Line from(LogEvent event) {
			return new Line(event.timestamp(), event.message(), event.taskId());
		}
	}
}
