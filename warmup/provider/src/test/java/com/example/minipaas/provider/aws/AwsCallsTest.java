package com.example.minipaas.provider.aws;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkClientException;

class AwsCallsTest {

	@Test
	void errorMessagesKeepCodeAndMessageButMaskAccountIds() {
		AwsServiceException denied = AwsServiceException.builder()
				.awsErrorDetails(AwsErrorDetails.builder()
						.errorCode("AccessDeniedException")
						.errorMessage("User: arn:aws:sts::123456789012:assumed-role/x is not authorized")
						.build())
				.build();

		assertThat(AwsCalls.errorMessage(denied))
				.isEqualTo("AccessDeniedException: User: arn:aws:sts::************:assumed-role/x is not authorized");
	}

	@Test
	void clientErrorsUseTheirMessageAndLongerNumbersAreKept() {
		assertThat(AwsCalls.errorMessage(SdkClientException.create("Connect timed out after 1234567890123 ms")))
				.isEqualTo("Connect timed out after 1234567890123 ms");
	}
}
