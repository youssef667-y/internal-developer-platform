package com.example.minipaas;

import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.FakeComputeProvider;
import com.example.minipaas.provider.ecs.EcsComputeProvider;
import com.example.minipaas.provider.ecs.CloudWatchLogSource;
import com.example.minipaas.provider.ecs.EcsSettings;
import com.example.minipaas.provider.logs.FakeLogSource;
import com.example.minipaas.provider.logs.LogSource;
import com.example.minipaas.provider.secrets.FakeSecretStore;
import com.example.minipaas.provider.secrets.SecretStore;
import com.example.minipaas.provider.secrets.SecretsManagerSecretStore;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.validation.annotation.Validated;

/**
 * Selects the providers with {@code provider.type}: {@code fake} (default, in memory) or
 * {@code ecs} (real AWS: ECS Fargate for compute, Secrets Manager for secrets and CloudWatch Logs
 * for logs, configured
 * through {@code provider.ecs.*}).
 */
@Configuration(proxyBeanMethods = false)
public class ProviderConfiguration {

	@Bean
	@ConditionalOnProperty(name = "provider.type", havingValue = "fake", matchIfMissing = true)
	ComputeProvider fakeComputeProvider() {
		return new FakeComputeProvider();
	}

	@Bean
	@ConditionalOnProperty(name = "provider.type", havingValue = "fake", matchIfMissing = true)
	SecretStore fakeSecretStore() {
		return new FakeSecretStore();
	}

	@Bean
	@ConditionalOnProperty(name = "provider.type", havingValue = "fake", matchIfMissing = true)
	LogSource fakeLogSource() {
		return new FakeLogSource();
	}

	@Configuration(proxyBeanMethods = false)
	@ConditionalOnProperty(name = "provider.type", havingValue = "ecs")
	@EnableConfigurationProperties(EcsProviderProperties.class)
	static class EcsProviderConfiguration {

		/**
		 * Credentials come from the AWS default chain, for example {@code AWS_PROFILE}. The client
		 * is closed with the application context.
		 */
		@Bean
		ComputeProvider ecsComputeProvider(EcsProviderProperties properties) {
			return new EcsComputeProvider(properties.toSettings());
		}

		/**
		 * Secrets go to AWS Secrets Manager in the same region as the services.
		 */
		@Bean
		SecretStore secretsManagerSecretStore(EcsProviderProperties properties) {
			return SecretsManagerSecretStore.forRegion(properties.region());
		}

		/**
		 * Container logs, from the log group the task definitions write to.
		 */
		@Bean
		LogSource cloudWatchLogSource(EcsProviderProperties properties) {
			return CloudWatchLogSource.forSettings(properties.toSettings());
		}
	}

	/**
	 * Bound from {@code provider.ecs.*}, or environment variables such as
	 * {@code PROVIDER_ECS_CLUSTER}. Lists accept comma-separated values.
	 */
	@Validated
	@ConfigurationProperties("provider.ecs")
	public record EcsProviderProperties(
			String region,
			@NotBlank String cluster,
			@NotEmpty List<String> subnets,
			@NotEmpty List<String> securityGroups,
			@NotBlank String executionRoleArn,
			@NotBlank String logGroup,
			@DefaultValue("true") boolean assignPublicIp,
			@NotBlank String vpcId,
			@NotBlank String listenerArn,
			String baseDomain) {

		EcsSettings toSettings() {
			return new EcsSettings(region, cluster, subnets, securityGroups, executionRoleArn, logGroup,
					assignPublicIp, vpcId, listenerArn, baseDomain);
		}
	}
}
