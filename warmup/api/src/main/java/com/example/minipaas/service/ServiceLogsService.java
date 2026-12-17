package com.example.minipaas.service;

import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.Service;
import com.example.minipaas.provider.ServiceSpec;
import com.example.minipaas.provider.logs.LogSource;
import com.example.minipaas.provider.logs.LogSource.LogPage;
import com.example.minipaas.provider.logs.LogSource.LogQuery;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A service's container logs. Like secrets, this reads from AWS during the request: logs are
 * observed state that nothing in the database holds. The service is resolved through
 * {@link ServiceLookup} first, so a tenant can only read its own services' logs.
 */
@org.springframework.stereotype.Service
public class ServiceLogsService {

	static final Duration DEFAULT_WINDOW = Duration.ofMinutes(15);
	static final Duration MAX_WINDOW = Duration.ofDays(7);
	static final int DEFAULT_LIMIT = 200;
	static final int MAX_LIMIT = 1000;
	static final int MAX_FILTER_LENGTH = 200;

	private final ServiceLookup lookup;
	private final LogSource logSource;
	private final TransactionTemplate transactions;

	ServiceLogsService(ServiceLookup lookup, LogSource logSource, PlatformTransactionManager transactionManager) {
		this.lookup = lookup;
		this.logSource = logSource;
		this.transactions = new TransactionTemplate(transactionManager);
		this.transactions.setReadOnly(true);
	}

	/**
	 * @param start defaults to 15 minutes before {@code end}
	 * @param end   defaults to now
	 */
	public LogsResponse read(UUID serviceId, Instant start, Instant end, Integer limit, String nextToken,
			String filter) {
		Instant to = end == null ? Instant.now() : end;
		Instant from = start == null ? to.minus(DEFAULT_WINDOW) : start;
		if (!from.isBefore(to)) {
			throw new IllegalArgumentException("start must be before end");
		}
		if (Duration.between(from, to).compareTo(MAX_WINDOW) > 0) {
			throw new IllegalArgumentException("At most 7 days of logs can be read at once");
		}
		int pageSize = limit == null ? DEFAULT_LIMIT : limit;
		if (pageSize < 1 || pageSize > MAX_LIMIT) {
			throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
		}
		String pattern = filter == null || filter.isBlank() ? null : filter.strip();
		if (pattern != null && pattern.length() > MAX_FILTER_LENGTH) {
			throw new IllegalArgumentException("filter must be at most " + MAX_FILTER_LENGTH + " characters");
		}

		// Read the service in a short transaction; the provider call happens outside it.
		ServiceSpec spec = transactions.execute(status -> {
			Service service = lookup.service(serviceId);
			Revision revision = lookup.desiredRevision(service);
			return new ServiceSpec(service.getId(), service.getTenantId(), service.getName(), revision.getPort(),
					revision.getHealthCheckPath());
		});
		LogPage page = logSource.read(spec, new LogQuery(from, to, pageSize, nextToken, pattern));
		return new LogsResponse(serviceId, from, to,
				page.events().stream().map(LogsResponse.Line::from).toList(), page.nextToken());
	}
}
