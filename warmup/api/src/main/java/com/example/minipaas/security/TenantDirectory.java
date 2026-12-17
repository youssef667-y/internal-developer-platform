package com.example.minipaas.security;

import com.example.minipaas.domain.Tenant;
import com.example.minipaas.domain.TenantRepository;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

/**
 * Maps tenant names (from Cognito groups) to tenant ids, registering a tenant the first time one
 * of its members signs in. Ids never change, so they are cached.
 */
@Component
public class TenantDirectory {

	private final TenantRepository tenantRepository;
	private final Map<String, UUID> ids = new ConcurrentHashMap<>();

	public TenantDirectory(TenantRepository tenantRepository) {
		this.tenantRepository = tenantRepository;
	}

	public UUID idFor(String name) {
		return ids.computeIfAbsent(name, this::findOrRegister);
	}

	private UUID findOrRegister(String name) {
		return tenantRepository.findByName(name).map(Tenant::getId).orElseGet(() -> {
			try {
				return tenantRepository.saveAndFlush(new Tenant(name)).getId();
			} catch (DataIntegrityViolationException registeredConcurrently) {
				return tenantRepository.findByName(name).orElseThrow(() -> registeredConcurrently).getId();
			}
		});
	}
}
