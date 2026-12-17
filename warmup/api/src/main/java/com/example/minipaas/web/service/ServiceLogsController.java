package com.example.minipaas.web.service;

import com.example.minipaas.service.LogsResponse;
import com.example.minipaas.service.ServiceLogsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Logs", description = "Container output, from CloudWatch Logs")
public class ServiceLogsController {

	private final ServiceLogsService logsService;

	public ServiceLogsController(ServiceLogsService logsService) {
		this.logsService = logsService;
	}

	@Operation(summary = "Container log lines, oldest first (default: the last 15 minutes, 200 lines)")
	@GetMapping("/services/{id}/logs")
	public LogsResponse logs(
			@PathVariable UUID id,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant start,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant end,
			@RequestParam(required = false) Integer limit,
			@RequestParam(required = false) String nextToken,
			@RequestParam(required = false) String filter) {
		return logsService.read(id, start, end, limit, nextToken, filter);
	}
}
