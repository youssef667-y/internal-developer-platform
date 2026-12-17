package com.example.minipaas;

import com.example.minipaas.service.CurrentTenant;
import com.example.minipaas.service.DevTenant;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Phase 1 behaviour: every request acts for the fixed development tenant.
 */
@Configuration(proxyBeanMethods = false)
class TenantConfiguration {

	@Bean
	CurrentTenant currentTenant() {
		return new DevTenant();
	}
}
