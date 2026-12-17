package com.example.minipaas.provider.aws;

import java.time.Duration;
import java.util.regex.Pattern;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.retry.RetryMode;

/**
 * Settings and error handling shared by every AWS client of the platform.
 */
public final class AwsCalls {

	/**
	 * Bounds every call, retries included, so that one reconciler step cannot outlive the
	 * reconciler's lease and an API request cannot hang on AWS.
	 */
	public static final Duration CALL_TIMEOUT = Duration.ofSeconds(15);
	public static final Duration CALL_ATTEMPT_TIMEOUT = Duration.ofSeconds(5);

	/** A 12-digit AWS account id, as it appears in ARNs inside error messages. */
	private static final Pattern ACCOUNT_ID = Pattern.compile("(?<!\\d)\\d{12}(?!\\d)");

	private AwsCalls() {
	}

	/**
	 * Standard retry mode retries throttling and transient errors with jittered backoff, within
	 * the timeouts above.
	 */
	public static void configure(ClientOverrideConfiguration.Builder configuration) {
		configuration.retryStrategy(RetryMode.STANDARD)
				.apiCallTimeout(CALL_TIMEOUT)
				.apiCallAttemptTimeout(CALL_ATTEMPT_TIMEOUT);
	}

	/**
	 * The AWS error code and message, without the request id and other noise. These messages are
	 * shown to tenants (as a deployment error or a condition), so account ids are masked.
	 */
	public static String errorMessage(SdkException exception) {
		String message;
		if (exception instanceof AwsServiceException serviceException
				&& serviceException.awsErrorDetails() != null
				&& serviceException.awsErrorDetails().errorMessage() != null) {
			AwsErrorDetails details = serviceException.awsErrorDetails();
			message = details.errorCode() == null
					? details.errorMessage()
					: details.errorCode() + ": " + details.errorMessage();
		} else {
			message = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
		}
		return maskAccountIds(message);
	}

	/**
	 * Replaces 12-digit account ids with {@code ************}.
	 */
	public static String maskAccountIds(String message) {
		return message == null ? null : ACCOUNT_ID.matcher(message).replaceAll("************");
	}
}
