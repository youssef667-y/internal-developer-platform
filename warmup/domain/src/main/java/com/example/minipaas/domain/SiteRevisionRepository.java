package com.example.minipaas.domain;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SiteRevisionRepository extends JpaRepository<SiteRevision, UUID> {

	List<SiteRevision> findTop20BySiteIdOrderByNumberDesc(UUID siteId);

	Optional<SiteRevision> findBySiteIdAndNumber(UUID siteId, int number);

	@Query("select coalesce(max(r.number), 0) from SiteRevision r where r.siteId = :siteId")
	int findMaxNumber(@Param("siteId") UUID siteId);
}
