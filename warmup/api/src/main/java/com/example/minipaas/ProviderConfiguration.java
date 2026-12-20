package com.example.minipaas;

import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.FakeComputeProvider;
import com.example.minipaas.provider.dashboards.DashboardProvider;
import com.example.minipaas.provider.dashboards.FakeDashboardProvider;
import com.example.minipaas.provider.dashboards.GrafanaDashboardProvider;
import com.example.minipaas.provider.ecs.CloudWatchLogSource;
import com.example.minipaas.provider.ecs.EcsComputeProvider;
import com.example.minipaas.provider.ecs.EcsSettings;
import com.example.minipaas.provider.logs.FakeLogSource;
import com.example.minipaas.provider.logs.LogSource;
import com.example.minipaas.provider.secrets.FakeSecretStore;
import com.example.minipaas.provider.secrets.SecretStore;
import com.example.minipaas.provider.secrets.SecretsManagerSecretStore;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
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
	ComputeProvider fakeComputeProvider(
			@Value("${provider.fake.rollout-observations:0}") int rolloutObservations,
			@Value("${provider.fake.failing-image-tag:}") String failingImageTag) {
		FakeComputeProvider provider = new FakeComputeProvider();
		provider.setRolloutObserves(rolloutObservations);
		provider.setFailingImageTag(failingImageTag);
		return provider;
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

	/**
	 * Per-service Grafana dashboards: through Grafana's HTTP API when {@code grafana.url} is set,
	 * in memory with the fake provider, otherwise none.
	 */
	@Bean
	DashboardProvider dashboardProvider(
			@Value("${grafana.url:}") String url,
			@Value("${grafana.token:}") String token,
			@Value("${grafana.username:}") String username,
			@Value("${grafana.password:}") String password,
			@Value("${provider.type:fake}") String providerType,
			@Value("classpath:grafana/service-dashboard.json") Resource template) throws IOException {
		if (url.isBlank()) {
			return "fake".equals(providerType) ? new FakeDashboardProvider() : DashboardProvider.NONE;
		}
		String dashboard = template.getContentAsString(StandardCharsets.UTF_8);
		if (!token.isBlank()) {
			return GrafanaDashboardProvider.withToken(url, token, dashboard);
		}
		if (!username.isBlank() && !password.isBlank()) {
			return GrafanaDashboardProvider.withBasicAuth(url, username, password, dashboard);
		}
		throw new IllegalStateException(
				"grafana.url is set: also set GRAFANA_TOKEN, or GRAFANA_USERNAME and GRAFANA_PASSWORD");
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
