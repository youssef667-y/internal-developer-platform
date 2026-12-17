package com.example.minipaas.domain;

import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.Query;

public interface RevisionRepository extends JpaRepository<Revision, UUID> {
	@Query("select coalesce(max(r.number), 0) from Revision r where r.service.id = :serviceId")
	int findHighestNumber(@Param("serviceId") UUID serviceId);
}
