package com.example.minipaas;

import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.FakeComputeProvider;
import com.example.minipaas.provider.database.DatabaseProvider;
import com.example.minipaas.provider.database.DatabaseSettings;
import com.example.minipaas.provider.database.FakeDatabaseProvider;
import com.example.minipaas.provider.database.RdsDatabaseProvider;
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
import com.example.minipaas.provider.site.CloudFrontSiteProvider;
import com.example.minipaas.provider.site.FakeSiteProvider;
import com.example.minipaas.provider.site.SiteProvider;
import com.example.minipaas.provider.site.SiteSettings;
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
	DatabaseProvider fakeDatabaseProvider(
			@Value("${provider.fake.database-create-observations:0}") int createObservations) {
		FakeDatabaseProvider provider = new FakeDatabaseProvider();
		provider.setCreateObservations(createObservations);
		return provider;
	}

	@Bean
	@ConditionalOnProperty(name = "provider.type", havingValue = "fake", matchIfMissing = true)
	SiteProvider fakeSiteProvider(@Value("${provider.fake.site-deploy-observations:0}") int deployObservations) {
		FakeSiteProvider provider = new FakeSiteProvider();
		provider.setDeployObservations(deployObservations);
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
	@EnableConfigurationProperties({EcsProviderProperties.class, RdsProviderProperties.class,
			SitesProviderProperties.class})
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
		 * PostgreSQL add-ons on RDS, in the services' VPC (ADR 0021). Without a DB subnet group
		 * the platform runs, and add-ons report that they are not configured.
		 */
		@Bean
		DatabaseProvider rdsDatabaseProvider(EcsProviderProperties ecs, RdsProviderProperties rds) {
			if (rds.subnetGroup() == null || rds.subnetGroup().isBlank()) {
				return DatabaseProvider.unavailable(
						"add-ons are not configured on this platform (PROVIDER_RDS_SUBNET_GROUP is not set)");
			}
			return RdsDatabaseProvider.forSettings(new DatabaseSettings(ecs.region(), ecs.vpcId(), rds.subnetGroup(),
					rds.instanceClass(), rds.storageGb(), rds.engineVersion(), rds.backupRetentionDays()));
		}

		/**
		 * Static sites on S3 and CloudFront (ADR 0024). Without a bucket the platform runs, and
		 * sites report that they are not configured.
		 */
		@Bean
		SiteProvider cloudFrontSiteProvider(EcsProviderProperties ecs, SitesProviderProperties sites) {
			if (sites.bucket() == null || sites.bucket().isBlank()) {
				return SiteProvider.unavailable(
						"static sites are not configured on this platform (PROVIDER_SITES_BUCKET is not set)");
			}
			return CloudFrontSiteProvider.forSettings(new SiteSettings(ecs.region(), sites.bucket(),
					sites.originAccessControlId(), sites.spaFunctionArn(), sites.apiFunctionArn(), sites.albDnsName()));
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
	 * Bound from {@code provider.rds.*}, or environment variables such as
	 * {@code PROVIDER_RDS_SUBNET_GROUP}.
	 */
	@ConfigurationProperties("provider.rds")
	public record RdsProviderProperties(
			String subnetGroup,
			String instanceClass,
			@DefaultValue("20") int storageGb,
			String engineVersion,
			@DefaultValue("1") int backupRetentionDays) {
	}

	/**
	 * Bound from {@code provider.sites.*}, or environment variables such as
	 * {@code PROVIDER_SITES_BUCKET}.
	 */
	@ConfigurationProperties("provider.sites")
	public record SitesProviderProperties(
			String bucket,
			String originAccessControlId,
			String spaFunctionArn,
			String apiFunctionArn,
			String albDnsName) {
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
