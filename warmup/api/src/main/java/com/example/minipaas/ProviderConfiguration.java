package com.example.minipaas;

import com.example.minipaas.provider.ComputeProvider;
import com.example.minipaas.provider.FakeComputeProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ProviderConfiguration {

	@Bean
	ComputeProvider computeProvider() {
		return new FakeComputeProvider();
	}
}
