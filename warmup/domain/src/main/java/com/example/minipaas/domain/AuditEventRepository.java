package com.example.minipaas.domain;

import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AuditEventRepository extends JpaRepository<AuditEvent, UUID> {

	Page<AuditEvent> findByTenantIdOrderByOccurredAtDescIdDesc(UUID tenantId, Pageable pageable);

	Page<AuditEvent> findByTenantIdAndServiceIdOrderByOccurredAtDescIdDesc(UUID tenantId, UUID serviceId,
			Pageable pageable);
}
