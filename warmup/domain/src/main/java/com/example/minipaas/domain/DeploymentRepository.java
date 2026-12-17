package com.example.minipaas.domain;

import java.util.UUID;
import java.util.Collection;
import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DeploymentRepository extends JpaRepository<Deployment, UUID> {
	Page<Deployment> findByServiceIdOrderByStartedAtDesc(UUID serviceId, Pageable pageable);
	List<Deployment> findByServiceIdAndRevisionIdAndStatusInOrderByStartedAtDesc(
			UUID serviceId, UUID revisionId, Collection<DeploymentStatus> statuses);
}
