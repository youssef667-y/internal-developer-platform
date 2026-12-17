package com.example.minipaas.domain;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RevisionRepository extends JpaRepository<Revision, UUID> {

	@Query("select coalesce(max(r.number), 0) from Revision r where r.service.id = :serviceId")
	int findHighestNumber(@Param("serviceId") UUID serviceId);

	Page<Revision> findByServiceId(UUID serviceId, Pageable pageable);

	/**
	 * A revision, only if it belongs to {@code serviceId}. A revision of another service is
	 * reported as missing, so its existence is not revealed.
	 */
	Optional<Revision> findByIdAndServiceId(UUID id, UUID serviceId);
}
