package com.example.minipaas;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.FakeComputeProvider;
import com.example.minipaas.provider.ecs.EcsComputeProvider;
import com.example.minipaas.provider.secrets.FakeSecretStore;
import com.example.minipaas.provider.secrets.SecretStore;
import com.example.minipaas.provider.secrets.SecretsManagerSecretStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Provider selection only; building the ECS client makes no AWS calls.
 */
class ProviderConfigurationTests {

	private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
			.withUserConfiguration(ProviderConfiguration.class);

	@Test
	void usesTheFakeProviderByDefault() {
		contextRunner.run(context -> {
			assertThat(context.getBean(ComputeProvider.class)).isInstanceOf(FakeComputeProvider.class);
			assertThat(context.getBean(SecretStore.class)).isInstanceOf(FakeSecretStore.class);
		});
	}

	@Test
	void buildsTheEcsProviderFromProperties() {
		contextRunner
				.withPropertyValues(
						"provider.type=ecs",
						"provider.ecs.region=eu-north-1",
						"provider.ecs.cluster=mini-paas-dev",
						"provider.ecs.subnets=subnet-a,subnet-b",
						"provider.ecs.security-groups=sg-tasks",
						"provider.ecs.execution-role-arn=arn:aws:iam::000000000000:role/execution",
						"provider.ecs.log-group=/mini-paas-dev/services",
						"provider.ecs.vpc-id=vpc-1",
						"provider.ecs.listener-arn=arn:aws:elasticloadbalancing:eu-north-1:000000000000:listener/app/lb/1/2")
				.run(context -> {
					assertThat(context).hasSingleBean(ComputeProvider.class);
					assertThat(context.getBean(ComputeProvider.class)).isInstanceOf(EcsComputeProvider.class);
					assertThat(context.getBean(SecretStore.class)).isInstanceOf(SecretsManagerSecretStore.class);
				});
	}

	@Test
	void failsFastWhenEcsSettingsAreMissing() {
		contextRunner
				.withPropertyValues("provider.type=ecs", "provider.ecs.region=eu-north-1")
				.run(context -> assertThat(context).hasFailed());
	}
}
