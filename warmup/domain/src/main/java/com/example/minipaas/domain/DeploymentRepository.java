package com.example.minipaas.domain;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DeploymentRepository extends JpaRepository<Deployment, UUID> {

	Page<Deployment> findByServiceIdOrderByCreatedAtDesc(UUID serviceId, Pageable pageable);

	/**
	 * The most recent deployment, which decides what the reconciler does with the service.
	 */
	Optional<Deployment> findFirstByServiceIdOrderByCreatedAtDesc(UUID serviceId);

	/**
	 * The most recent deployment in {@code status}, for example the last one that succeeded.
	 */
	Optional<Deployment> findFirstByServiceIdAndStatusOrderByCreatedAtDesc(UUID serviceId, DeploymentStatus status);

	/**
	 * The most recent deployment in {@code status} of a revision other than {@code revisionId}:
	 * for a rollback, the last revision that worked before the current one.
	 */
	Optional<Deployment> findFirstByServiceIdAndStatusAndRevisionIdNotOrderByCreatedAtDesc(
			UUID serviceId, DeploymentStatus status, UUID revisionId);

	List<Deployment> findByServiceIdAndStatusIn(UUID serviceId, Collection<DeploymentStatus> statuses);

	/**
	 * Deployments still under way that started before {@code createdBefore}: stalled rollouts.
	 */
	long countByStatusInAndCreatedAtBefore(java.util.Collection<DeploymentStatus> statuses, Instant createdBefore);
}
