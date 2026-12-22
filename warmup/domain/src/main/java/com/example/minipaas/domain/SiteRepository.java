package com.example.minipaas.domain;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Static sites, with the same lease queries as {@link AddonRepository} (ADR 0014).
 */
public interface SiteRepository extends JpaRepository<Site, UUID> {

	Optional<Site> findByIdAndTenantId(UUID id, UUID tenantId);

	List<Site> findByApplicationIdAndStatusNotOrderByCreatedAt(UUID applicationId, SiteStatus status);

	Optional<Site> findByApplicationIdAndNameAndStatusNot(UUID applicationId, String name, SiteStatus status);

	long countByTenantIdAndStatusNot(UUID tenantId, SiteStatus status);

	/** Live sites whose {@code /api/*} goes to the service: while there is one, it is not deleted. */
	List<Site> findByApiServiceIdAndStatusNot(UUID apiServiceId, SiteStatus status);

	/**
	 * Sites on their way somewhere (created, switching builds, retried after a failure, or deleted)
	 * that are neither leased nor waiting.
	 */
	@Query(value = """
			select id from sites
			where status in ('CREATING', 'DEPLOYING', 'DEGRADED', 'DELETING')
			  and (locked_until is null or locked_until <= :now)
			order by updated_at
			limit :limit
			""", nativeQuery = true)
	List<UUID> findIdsNeedingReconcile(@Param("now") Instant now, @Param("limit") int limit);

	/** Every live site that is neither leased nor waiting, for the periodic drift check. */
	@Query(value = """
			select id from sites
			where status <> 'DELETED'
			  and (locked_until is null or locked_until <= :now)
			order by updated_at
			limit :limit
			""", nativeQuery = true)
	List<UUID> findIdsDueForResync(@Param("now") Instant now, @Param("limit") int limit);

	/** Takes the lease; see {@link ServiceRepository#claimLease}. */
	@Modifying
	@Query(value = """
			update sites
			set locked_until = :leaseExpiresAt, lease_token = :leaseToken
			where id = (
				select candidate.id
				from sites candidate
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

	@Modifying
	@Query(value = """
			update sites
			set locked_until = null, lease_token = null, reconcile_attempts = 0
			where id = :id and lease_token = :leaseToken
			""", nativeQuery = true)
	int releaseLease(@Param("id") UUID id, @Param("leaseToken") UUID leaseToken);

	@Modifying
	@Query(value = """
			update sites
			set locked_until = :retryAt, lease_token = null, reconcile_attempts = reconcile_attempts + 1
			where id = :id and lease_token = :leaseToken
			""", nativeQuery = true)
	int releaseLeaseWithBackoff(
			@Param("id") UUID id,
			@Param("leaseToken") UUID leaseToken,
			@Param("retryAt") Instant retryAt);

	@Modifying
	@Query(value = """
			update sites
			set locked_until = :checkAt, lease_token = null, reconcile_attempts = 0
			where id = :id and lease_token = :leaseToken
			""", nativeQuery = true)
	int releaseLeaseUntil(
			@Param("id") UUID id,
			@Param("leaseToken") UUID leaseToken,
			@Param("checkAt") Instant checkAt);

	@Modifying
	@Query(value = """
			update sites
			set locked_until = :leaseExpiresAt
			where id = :id and lease_token = :leaseToken
			""", nativeQuery = true)
	int renewLease(
			@Param("id") UUID id,
			@Param("leaseToken") UUID leaseToken,
			@Param("leaseExpiresAt") Instant leaseExpiresAt);

	@Query(value = "select reconcile_attempts from sites where id = :id", nativeQuery = true)
	int findReconcileAttempts(@Param("id") UUID id);
}
