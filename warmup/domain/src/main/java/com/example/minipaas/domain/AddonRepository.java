package com.example.minipaas.domain;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Add-ons, with the same lease queries as {@link ServiceRepository} (ADR 0014): a lease with a
 * fencing token, backoff after failures, and a short wait while AWS works.
 */
public interface AddonRepository extends JpaRepository<Addon, UUID> {

	Optional<Addon> findByIdAndTenantId(UUID id, UUID tenantId);

	List<Addon> findByApplicationIdAndStatusNotOrderByCreatedAt(UUID applicationId, AddonStatus status);

	/** The add-ons of the application whose deletion was requested, each with its final snapshot. */
	List<Addon> findByApplicationIdAndFinalSnapshotNameNotNullOrderByCreatedAt(UUID applicationId);

	Optional<Addon> findByApplicationIdAndNameAndStatusNot(UUID applicationId, String name, AddonStatus status);


	long countByTenantIdAndStatusNot(UUID tenantId, AddonStatus status);

	List<Addon> findByIdIn(Collection<UUID> ids);

	/**
	 * Live services whose desired revision needs the add-on. While there is one, the add-on is
	 * not deleted.
	 */
	@Query(value = """
			select s.id from services s
			join revision_addons ra on ra.revision_id = s.desired_revision_id
			where ra.addon_id = :addonId and s.status <> 'DELETED'
			""", nativeQuery = true)
	List<UUID> findLiveDependentServiceIds(@Param("addonId") UUID addonId);

	/**
	 * Add-ons on their way somewhere (being created, retried after a failure, or deleted) that are
	 * neither leased nor waiting.
	 */
	@Query(value = """
			select id from addons
			where status in ('CREATING', 'DEGRADED', 'DELETING')
			  and (locked_until is null or locked_until <= :now)
			order by updated_at
			limit :limit
			""", nativeQuery = true)
	List<UUID> findIdsNeedingReconcile(@Param("now") Instant now, @Param("limit") int limit);

	/** Every live add-on that is neither leased nor waiting, for the periodic drift check. */
	@Query(value = """
			select id from addons
			where status <> 'DELETED'
			  and (locked_until is null or locked_until <= :now)
			order by updated_at
			limit :limit
			""", nativeQuery = true)
	List<UUID> findIdsDueForResync(@Param("now") Instant now, @Param("limit") int limit);

	@Query("select count(a) from Addon a where a.status <> com.example.minipaas.domain.AddonStatus.DELETED "
			+ "and a.status <> com.example.minipaas.domain.AddonStatus.AVAILABLE")
	long countWaitingForReconcile();

	/** Takes the lease; see {@link ServiceRepository#claimLease}. */
	@Modifying
	@Query(value = """
			update addons
			set locked_until = :leaseExpiresAt, lease_token = :leaseToken
			where id = (
				select candidate.id
				from addons candidate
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
			update addons
			set locked_until = null, lease_token = null, reconcile_attempts = 0
			where id = :id and lease_token = :leaseToken
			""", nativeQuery = true)
	int releaseLease(@Param("id") UUID id, @Param("leaseToken") UUID leaseToken);

	@Modifying
	@Query(value = """
			update addons
			set locked_until = :retryAt, lease_token = null, reconcile_attempts = reconcile_attempts + 1
			where id = :id and lease_token = :leaseToken
			""", nativeQuery = true)
	int releaseLeaseWithBackoff(
			@Param("id") UUID id,
			@Param("leaseToken") UUID leaseToken,
			@Param("retryAt") Instant retryAt);

	@Modifying
	@Query(value = """
			update addons
			set locked_until = :checkAt, lease_token = null, reconcile_attempts = 0
			where id = :id and lease_token = :leaseToken
			""", nativeQuery = true)
	int releaseLeaseUntil(
			@Param("id") UUID id,
			@Param("leaseToken") UUID leaseToken,
			@Param("checkAt") Instant checkAt);

	@Modifying
	@Query(value = """
			update addons
			set locked_until = :leaseExpiresAt
			where id = :id and lease_token = :leaseToken
			""", nativeQuery = true)
	int renewLease(
			@Param("id") UUID id,
			@Param("leaseToken") UUID leaseToken,
			@Param("leaseExpiresAt") Instant leaseExpiresAt);

	@Query(value = "select reconcile_attempts from addons where id = :id", nativeQuery = true)
	int findReconcileAttempts(@Param("id") UUID id);
}
