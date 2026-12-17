package com.example.minipaas.provider.ecs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ServiceSpec;
import com.example.minipaas.provider.logs.LogSource.LogPage;
import com.example.minipaas.provider.logs.LogSource.LogQuery;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.CloudWatchLogsException;
import software.amazon.awssdk.services.cloudwatchlogs.model.FilterLogEventsRequest;
import software.amazon.awssdk.services.cloudwatchlogs.model.FilterLogEventsResponse;
import software.amazon.awssdk.services.cloudwatchlogs.model.FilteredLogEvent;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResourceNotFoundException;

class CloudWatchLogSourceTest {

	private static final UUID TENANT = UUID.fromString("00000000-0000-0000-0000-000000000001");
	private static final ServiceSpec SPEC = new ServiceSpec(UUID.randomUUID(), TENANT, "demo", 8080, "/");
	private static final Instant START = Instant.parse("2026-12-17T10:00:00Z");
	private static final Instant END = Instant.parse("2026-12-17T10:15:00Z");

	private CloudWatchLogsClient client;
	private CloudWatchLogSource source;

	@BeforeEach
	void setUp() {
		client = mock(CloudWatchLogsClient.class);
		source = new CloudWatchLogSource(client, "/mini-paas-dev/services");
	}

	@Test
	void readsOnlyTheServicesStreamsInTheWindow() {
		when(client.filterLogEvents(any(FilterLogEventsRequest.class))).thenReturn(FilterLogEventsResponse.builder()
				.events(FilteredLogEvent.builder()
						.timestamp(START.plusSeconds(5).toEpochMilli())
						.logStreamName("paas-00000000-demo/app/0123456789abcdef")
						.message("GET / 200\n")
						.build())
				.nextToken("more")
				.build());

		LogPage page = source.read(SPEC, new LogQuery(START, END, 100, "token-1", "ERROR"));

		ArgumentCaptor<FilterLogEventsRequest> request = ArgumentCaptor.forClass(FilterLogEventsRequest.class);
		verify(client).filterLogEvents(request.capture());
		assertThat(request.getValue().logGroupName()).isEqualTo("/mini-paas-dev/services");
		assertThat(request.getValue().logStreamNamePrefix())
				.as("the slash keeps demo from matching demo-api").isEqualTo("paas-00000000-demo/");
		assertThat(request.getValue().startTime()).isEqualTo(START.toEpochMilli());
		assertThat(request.getValue().endTime()).isEqualTo(END.toEpochMilli() - 1);
		assertThat(request.getValue().limit()).isEqualTo(100);
		assertThat(request.getValue().nextToken()).isEqualTo("token-1");
		assertThat(request.getValue().filterPattern()).isEqualTo("ERROR");
		assertThat(page.nextToken()).isEqualTo("more");
		assertThat(page.events()).singleElement().satisfies(event -> {
			assertThat(event.taskId()).isEqualTo("0123456789abcdef");
			assertThat(event.message()).isEqualTo("GET / 200");
			assertThat(event.timestamp()).isEqualTo(START.plusSeconds(5));
		});
	}

	@Test
	void aMissingLogGroupMeansNoLogsYet() {
		when(client.filterLogEvents(any(FilterLogEventsRequest.class)))
				.thenThrow(ResourceNotFoundException.builder().message("missing").build());

		assertThat(source.read(SPEC, new LogQuery(START, END, 10, null, null)).events()).isEmpty();
	}

	@Test
	void otherErrorsBecomeProviderFailures() {
		when(client.filterLogEvents(any(FilterLogEventsRequest.class))).thenThrow(CloudWatchLogsException.builder()
				.awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDeniedException")
						.errorMessage("not allowed for arn:aws:iam::123456789012:role/x").build())
				.build());

		assertThatThrownBy(() -> source.read(SPEC, new LogQuery(START, END, 10, null, null)))
				.isInstanceOf(ProviderFailure.class)
				.hasMessageContaining("READ_LOGS failed: AccessDeniedException")
				.hasMessageNotContaining("123456789012");
	}
}
