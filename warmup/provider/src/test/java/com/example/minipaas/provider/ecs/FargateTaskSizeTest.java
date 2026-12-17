package com.example.minipaas.provider.ecs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class FargateTaskSizeTest {

	@Test
	void acceptsSupportedCombinations() {
		assertThat(FargateTaskSize.isSupported(256, 512)).isTrue();
		assertThat(FargateTaskSize.isSupported(256, 2048)).isTrue();
		assertThat(FargateTaskSize.isSupported(512, 3072)).isTrue();
		assertThat(FargateTaskSize.isSupported(1024, 8192)).isTrue();
		assertThat(FargateTaskSize.isSupported(4096, 30720)).isTrue();
		assertThat(FargateTaskSize.isSupported(16384, 122880)).isTrue();
	}

	@Test
	void rejectsUnsupportedCombinations() {
		assertThat(FargateTaskSize.isSupported(256, 1536)).isFalse();
		assertThat(FargateTaskSize.isSupported(256, 4096)).isFalse();
		assertThat(FargateTaskSize.isSupported(512, 512)).isFalse();
		assertThat(FargateTaskSize.isSupported(1024, 2500)).isFalse();
		assertThat(FargateTaskSize.isSupported(300, 1024)).isFalse();
	}

	@Test
	void explainsWhichMemoryValuesAreValid() {
		assertThatThrownBy(() -> FargateTaskSize.validate(256, 4096))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessage("Fargate does not support 4096 MiB of memory with cpu 256; "
						+ "use 512-1024 MiB in steps of 512 or 2048 MiB");
	}

	@Test
	void explainsWhichCpuValuesAreValid() {
		assertThatThrownBy(() -> FargateTaskSize.validate(300, 1024))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("[256, 512, 1024, 2048, 4096, 8192, 16384]");
	}
}
