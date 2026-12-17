package com.example.minipaas.provider.ecs;

import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import com.example.minipaas.provider.ServiceSpec;
import com.example.minipaas.provider.aws.AwsCalls;
import com.example.minipaas.provider.logs.LogSource;
import java.time.Instant;
import java.util.List;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClientBuilder;
import software.amazon.awssdk.services.cloudwatchlogs.model.FilterLogEventsRequest;
import software.amazon.awssdk.services.cloudwatchlogs.model.FilterLogEventsResponse;
import software.amazon.awssdk.services.cloudwatchlogs.model.FilteredLogEvent;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResourceNotFoundException;

/**
 * Reads container logs from CloudWatch Logs, where the {@code awslogs} driver of every task
 * definition sends them. Streams are named {@code <family>/<container>/<task id>} and the family
 * is the service's resource name, so the prefix {@code <family>/} selects exactly one service's
 * streams: the trailing slash keeps {@code demo} from matching {@code demo-api}.
 */
public class CloudWatchLogSource implements LogSource, AutoCloseable {

	private final CloudWatchLogsClient logs;
	private final String logGroup;

	public static CloudWatchLogSource forSettings(EcsSettings settings) {
		CloudWatchLogsClientBuilder builder = CloudWatchLogsClient.builder().overrideConfiguration(AwsCalls::configure);
		if (settings.hasRegion()) {
			builder.region(Region.of(settings.region()));
		}
		return new CloudWatchLogSource(builder.build(), settings.logGroup());
	}

	CloudWatchLogSource(CloudWatchLogsClient logs, String logGroup) {
		this.logs = logs;
		this.logGroup = logGroup;
	}

	@Override
	public LogPage read(ServiceSpec spec, LogQuery query) {
		String prefix = streamPrefix(spec);
		try {
			FilterLogEventsResponse response = logs.filterLogEvents(FilterLogEventsRequest.builder()
					.logGroupName(logGroup)
					.logStreamNamePrefix(prefix)
					.startTime(query.start().toEpochMilli())
					.endTime(query.end().toEpochMilli() - 1)
					.limit(query.limit())
					.nextToken(query.nextToken())
					.filterPattern(query.filterPattern())
					.build());
			List<LogEvent> events = response.events().stream()
					.map(event -> toEvent(event, prefix))
					.toList();
			return new LogPage(events, response.nextToken());
		} catch (ResourceNotFoundException noLogsYet) {
			return new LogPage(List.of(), null);
		} catch (SdkException exception) {
			throw new ProviderFailure(ProviderOperation.READ_LOGS, AwsCalls.errorMessage(exception), exception);
		}
	}

	@Override
	public void close() {
		logs.close();
	}

	static String streamPrefix(ServiceSpec spec) {
		return EcsComputeProvider.resourceName(spec) + "/";
	}

	private static LogEvent toEvent(FilteredLogEvent event, String prefix) {
		String stream = event.logStreamName() == null ? "" : event.logStreamName();
		String taskId = stream.startsWith(prefix) ? stream.substring(stream.lastIndexOf('/') + 1) : stream;
		String message = event.message() == null ? "" : event.message().stripTrailing();
		return new LogEvent(Instant.ofEpochMilli(event.timestamp()), message, taskId);
	}
}
