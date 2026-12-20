package com.example.minipaas.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ServiceRepository extends JpaRepository<Service, UUID> {
	boolean existsByTenantIdAndName(UUID tenantId, String name);
	Page<Service> findByTenantId(UUID tenantId, Pageable pageable);

	List<Service> findByApplicationIdAndStatusNotOrderByCreatedAt(UUID applicationId, ServiceStatus status);

	/**
	 * Services whose desired state changed since the last successful reconcile, or whose rollout
	 * is under way, and that are neither leased nor backing off.
	 */
	@Query("""
			select s.id from Service s
			where (s.observedGeneration < s.generation
			       or s.status = com.example.minipaas.domain.ServiceStatus.DEPLOYING)
			  and s.status <> com.example.minipaas.domain.ServiceStatus.DELETED
			  and (s.lockedUntil is null or s.lockedUntil <= :now)
			order by s.updatedAt
			""")
	List<UUID> findIdsNeedingReconcile(@Param("now") Instant now, Limit limit);

	/**
	 * Services whose desired state is not reached yet, leased or not: the reconciler's queue depth.
	 */
	@Query("""
			select count(s) from Service s
			where (s.observedGeneration < s.generation
			       or s.status = com.example.minipaas.domain.ServiceStatus.DEPLOYING)
			  and s.status <> com.example.minipaas.domain.ServiceStatus.DELETED
			""")
	long countWaitingForReconcile();

	/**
	 * Services held back after failed reconciles.
	 */
	@Query(value = """
			select count(*) from services
			where status <> 'DELETED' and reconcile_attempts > 0 and locked_until > :now
			""", nativeQuery = true)
	long countBackingOff(@Param("now") Instant now);

	/**
	 * One row per live service for the per-service gauges: id, tenant id, name, desired replicas,
	 * running replicas, desired revision number and live revision number (the revision of the
	 * newest successful deployment). Capped, to bound the metrics' cardinality.
	 */
	@Query(value = """
			select s.id, s.tenant_id, s.name, s.replicas, coalesce(s.running_replicas, 0),
			       desired.number,
			       (select r.number from deployments d join revisions r on r.id = d.revision_id
			        where d.service_id = s.id and d.status = 'SUCCEEDED'
			        order by d.finished_at desc nulls last limit 1)
			from services s
			left join revisions desired on desired.id = s.desired_revision_id
			where s.status <> 'DELETED'
			order by s.created_at
			limit 2000
			""", nativeQuery = true)
	List<Object[]> findServiceGaugeRows();

	/**
	 * Number of services per status, as rows of (status, count).
	 */
	@Query("select s.status, count(s) from Service s group by s.status")
	List<Object[]> countByStatus();

	/**
	 * Every live service that is neither leased nor backing off, for the periodic full resync
	 * that corrects drift.
	 */
	@Query("""
			select s.id from Service s
			where s.status <> com.example.minipaas.domain.ServiceStatus.DELETED
			  and (s.lockedUntil is null or s.lockedUntil <= :now)
			order by s.updatedAt
			""")
	List<UUID> findIdsDueForResync(@Param("now") Instant now, Limit limit);

	/**
	 * Takes the reconcile lease on one service. Returns 1 when the lease was taken, 0 when the
	 * service is deleted, leased by another reconciler, backing off, or row-locked by a
	 * concurrent claim. An expired lease (a crashed reconciler) can be taken over.
	 */
	@Modifying
	@Query(value = """
			update services
			set locked_until = :leaseExpiresAt, lease_token = :leaseToken
			where id = (
				select candidate.id
				from services candidate
				where candidate.id = :id
				  and candidate.status <> 'DELETED'
				  and (candidate.locked_until is null or candidate.locked_until <= :now)
				for update skip locked
			)
			""", nativeQuery = true)
	int claimLease(
			@Param("id") UUID id,
			@Param("leaseToken") UUID leaseToken,
			@Param("now") Instant now,
			@Param("leaseExpiresAt") Instant leaseExpiresAt);

	/**
	 * Releases the lease after a successful reconcile and resets the backoff. Returns 0 if the
	 * lease token no longer matches, meaning another reconciler took over an expired lease.
	 */
	@Modifying
	@Query(value = """
			update services
			set locked_until = null, lease_token = null, reconcile_attempts = 0
			where id = :id and lease_token = :leaseToken
			""", nativeQuery = true)
	int releaseLease(@Param("id") UUID id, @Param("leaseToken") UUID leaseToken);

	/**
	 * Releases the lease after a failed reconcile and holds the service back until
	 * {@code retryAt}. Returns 0 if the lease token no longer matches.
	 */
	@Modifying
	@Query(value = """
			update services
			set locked_until = :retryAt, lease_token = null, reconcile_attempts = reconcile_attempts + 1
			where id = :id and lease_token = :leaseToken
			""", nativeQuery = true)
	int releaseLeaseWithBackoff(
			@Param("id") UUID id,
			@Param("leaseToken") UUID leaseToken,
			@Param("retryAt") Instant retryAt);

	/**
	 * Releases the lease of a service whose rollout is still under way and looks at it again at
	 * {@code checkAt}. Waiting is not a failure, so the attempt counter is reset. Returns 0 if
	 * the lease token no longer matches.
	 */
	@Modifying
	@Query(value = """
			update services
			set locked_until = :checkAt, lease_token = null, reconcile_attempts = 0
			where id = :id and lease_token = :leaseToken
			""", nativeQuery = true)
	int releaseLeaseUntil(
			@Param("id") UUID id,
			@Param("leaseToken") UUID leaseToken,
			@Param("checkAt") Instant checkAt);

	/**
	 * Extends a lease that is still held. Returns 0 if the token no longer matches, meaning the
	 * lease expired and another reconciler took the service over.
	 */
	@Modifying
	@Query(value = """
			update services
			set locked_until = :leaseExpiresAt
			where id = :id and lease_token = :leaseToken
			""", nativeQuery = true)
	int renewLease(
			@Param("id") UUID id,
			@Param("leaseToken") UUID leaseToken,
			@Param("leaseExpiresAt") Instant leaseExpiresAt);

	@Query(value = "select reconcile_attempts from services where id = :id", nativeQuery = true)
	int findReconcileAttempts(@Param("id") UUID id);
}
