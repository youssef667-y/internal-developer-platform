package com.example.minipaas.domain;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface ApplicationRepository extends JpaRepository<Application, UUID> {

	Optional<Application> findByIdAndTenantId(UUID id, UUID tenantId);

	boolean existsByTenantIdAndNameAndStatusNot(UUID tenantId, String name, ApplicationStatus status);

	Page<Application> findByTenantIdAndStatusNot(UUID tenantId, ApplicationStatus status, Pageable pageable);

	/**
	 * Applications being deleted whose services, add-ons and sites are all gone.
	 */
	@Query(value = """
			select a.id from applications a
			where a.status = 'DELETING'
			  and not exists (select 1 from services s where s.application_id = a.id and s.status <> 'DELETED')
			  and not exists (select 1 from addons d where d.application_id = a.id and d.status <> 'DELETED')
			  and not exists (select 1 from sites t where t.application_id = a.id and t.status <> 'DELETED')
			""", nativeQuery = true)
	List<UUID> findIdsOfEmptyDeletingApplications();
}
