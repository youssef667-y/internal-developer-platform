package com.example.minipaas.domain;

import java.util.UUID;
import java.time.Instant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ServiceRepository extends JpaRepository<Service, UUID> {
	boolean existsByTenantIdAndName(UUID tenantId, String name);
	Page<Service> findByTenantId(UUID tenantId, Pageable pageable);

	@Modifying
	@Query(value = """
			update services
			set locked_until = :lockedUntil, updated_at = :now
			where id = (
				select candidate.id
				from services candidate
				where candidate.status <> 'DELETED'
				  and (
					candidate.observed_generation < candidate.generation
					or (:includeDrift = true and candidate.status in ('PENDING', 'DEPLOYING', 'RUNNING', 'DEGRADED'))
				  )
				  and (candidate.locked_until is null or candidate.locked_until <= :now)
				order by candidate.updated_at
				for update skip locked
				limit 1
			)
			""", nativeQuery = true)
	int claimNext(
			@Param("now") Instant now,
			@Param("lockedUntil") Instant lockedUntil,
			@Param("includeDrift") boolean includeDrift);

	@Query(value = """
			select count(*)
			from services candidate
			where candidate.status <> 'DELETED'
			  and (candidate.observed_generation < candidate.generation
			       or candidate.status in ('PENDING', 'DEPLOYING', 'RUNNING', 'DEGRADED'))
			  and (candidate.locked_until is null or candidate.locked_until <= :now)
			""", nativeQuery = true)
	long countEligible(@Param("now") Instant now);

	Service findFirstByLockedUntilOrderByUpdatedAtAsc(Instant lockedUntil);

	@Modifying
	@Query("update Service s set s.lockedUntil = null where s.id = :id")
	int releaseLock(@Param("id") UUID id);
}
