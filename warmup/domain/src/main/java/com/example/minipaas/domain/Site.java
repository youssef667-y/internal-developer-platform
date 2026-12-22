package com.example.minipaas.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A static site of an application (ADR 0024): uploaded builds in S3, served by a CloudFront
 * distribution of its own, with {@code /api/*} going to one of the application's web services.
 *
 * <p>What should be served is {@link #getDesiredRevisionId()}; every change of it raises the
 * generation, and the reconciler reports the generation it finished rolling out. The site is
 * {@code LIVE} only when the two match.
 */
@Entity
@Table(name = "sites")
public class Site {

	/** Like add-on names: lowercase letters, digits and single hyphens, starting with a letter. */
	public static final Pattern NAME = Pattern.compile("[a-z](-?[a-z0-9])*");
	public static final int MAX_NAME_LENGTH = 40;

	@Id
	private UUID id;

	@Column(name = "tenant_id", nullable = false)
	private UUID tenantId;

	@Column(name = "application_id", nullable = false)
	private UUID applicationId;

	@Column(nullable = false, length = 100)
	private String name;

	@Column(name = "api_service_id")
	private UUID apiServiceId;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 30)
	private SiteStatus status;

	@Column(name = "desired_revision_id")
	private UUID desiredRevisionId;

	@Column(name = "live_revision_id")
	private UUID liveRevisionId;

	@Column(nullable = false)
	private long generation;

	@Column(name = "observed_generation", nullable = false)
	private long observedGeneration;

	@Column(name = "distribution_id")
	private String distributionId;

	@Column(name = "domain_name")
	private String domainName;

	@Column(name = "last_error")
	private String lastError;

	/** Lease expiry or retry time, written only by the lease queries in {@link SiteRepository}. */
	@Column(name = "locked_until", insertable = false, updatable = false)
	private Instant lockedUntil;

	@Version
	@Column(nullable = false)
	private Long version;

	@Column(name = "created_at", nullable = false)
	private Instant createdAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	protected Site() {
	}

	/**
	 * A new site, with the id its first build was uploaded under.
	 */
	public Site(UUID id, UUID tenantId, UUID applicationId, String name, UUID apiServiceId) {
		if (name == null || name.length() > MAX_NAME_LENGTH || !NAME.matcher(name).matches()) {
			throw new IllegalArgumentException("invalid site name: " + name);
		}
		this.id = Objects.requireNonNull(id);
		this.tenantId = tenantId;
		this.applicationId = applicationId;
		this.name = name;
		this.apiServiceId = apiServiceId;
		this.status = SiteStatus.CREATING;
		this.generation = 1;
		this.observedGeneration = 0;
		this.createdAt = Instant.now();
		this.updatedAt = this.createdAt;
	}

	/** The S3 prefix of one of the site's builds, without a leading or trailing slash. */
	public static String revisionPrefix(UUID siteId, UUID revisionId) {
		return sitePrefix(siteId) + "/" + revisionId;
	}

	/** The S3 prefix of all of the site's builds. */
	public static String sitePrefix(UUID siteId) {
		return "sites/" + siteId;
	}

	public boolean isDeletingOrDeleted() {
		return status == SiteStatus.DELETING || status == SiteStatus.DELETED;
	}

	/** Whether CloudFront serves the desired build and nothing is left to do. */
	public boolean isLive() {
		return status == SiteStatus.LIVE && observedGeneration >= generation;
	}

	/**
	 * Asks for {@code revisionId} to be served: a new build or a rollback.
	 *
	 * @return false if it is already the desired build
	 */
	public boolean deploy(UUID revisionId) {
		if (isDeletingOrDeleted()) {
			throw new IllegalStateException("site " + id + " is being deleted");
		}
		if (revisionId.equals(desiredRevisionId)) {
			return false;
		}
		boolean first = desiredRevisionId == null;
		this.desiredRevisionId = revisionId;
		if (!first) {
			this.generation++;
			this.status = SiteStatus.DEPLOYING;
		}
		this.lastError = null;
		this.updatedAt = Instant.now();
		return true;
	}

	/** Records what the reconciler created, while the distribution is still deploying. */
	public void markProgressing(String distributionId, String domainName) {
		if (isDeletingOrDeleted()) {
			return;
		}
		boolean changed = !Objects.equals(this.distributionId, distributionId)
				|| !Objects.equals(this.domainName, domainName) || lastError != null
				|| status == SiteStatus.DEGRADED || status == SiteStatus.LIVE;
		if (!changed) {
			return;
		}
		this.distributionId = distributionId;
		this.domainName = domainName;
		this.lastError = null;
		if (status == SiteStatus.DEGRADED || status == SiteStatus.LIVE) {
			this.status = liveRevisionId == null ? SiteStatus.CREATING : SiteStatus.DEPLOYING;
		}
		this.updatedAt = Instant.now();
	}

	/**
	 * Records that generation {@code rolledOut}, serving {@code revisionId}, is completely rolled
	 * out. A result for an older generation (a rollout that a newer request overtook) still records
	 * what is live but leaves the site deploying.
	 */
	public void markLive(long rolledOut, UUID revisionId, String distributionId, String domainName) {
		if (isDeletingOrDeleted() || rolledOut < observedGeneration) {
			return;
		}
		long observed = Math.min(rolledOut, generation);
		SiteStatus next = observed >= generation ? SiteStatus.LIVE : SiteStatus.DEPLOYING;
		if (observed == observedGeneration && next == status && lastError == null
				&& Objects.equals(revisionId, liveRevisionId) && Objects.equals(distributionId, this.distributionId)
				&& Objects.equals(domainName, this.domainName)) {
			return; // the periodic resync of a live site: nothing to record
		}
		this.observedGeneration = observed;
		this.liveRevisionId = revisionId;
		this.distributionId = distributionId;
		this.domainName = domainName;
		this.lastError = null;
		this.status = observedGeneration >= generation ? SiteStatus.LIVE : SiteStatus.DEPLOYING;
		this.updatedAt = Instant.now();
	}

	/**
	 * Records a failure. A site being deleted stays {@code DELETING} so that the deletion is
	 * retried; otherwise the live build, if any, keeps being served.
	 */
	public void markDegraded(String error) {
		if (status == SiteStatus.DELETED
				|| (Objects.equals(lastError, error) && (status == SiteStatus.DEGRADED || status == SiteStatus.DELETING))) {
			return;
		}
		this.lastError = error;
		if (status != SiteStatus.DELETING) {
			this.status = SiteStatus.DEGRADED;
		}
		this.updatedAt = Instant.now();
	}

	public void markDeleting() {
		if (isDeletingOrDeleted()) {
			return;
		}
		this.status = SiteStatus.DELETING;
		this.lastError = null;
		this.updatedAt = Instant.now();
	}

	public void markDeleted() {
		if (status == SiteStatus.DELETED) {
			return;
		}
		this.status = SiteStatus.DELETED;
		this.lastError = null;
		this.updatedAt = Instant.now();
	}

	public UUID getId() { return id; }
	public UUID getTenantId() { return tenantId; }
	public UUID getApplicationId() { return applicationId; }
	public String getName() { return name; }
	public UUID getApiServiceId() { return apiServiceId; }
	public SiteStatus getStatus() { return status; }
	public UUID getDesiredRevisionId() { return desiredRevisionId; }
	public UUID getLiveRevisionId() { return liveRevisionId; }
	public long getGeneration() { return generation; }
	public long getObservedGeneration() { return observedGeneration; }
	public String getDistributionId() { return distributionId; }
	public String getDomainName() { return domainName; }
	public String getLastError() { return lastError; }
	public Instant getLockedUntil() { return lockedUntil; }
	public Long getVersion() { return version; }
	public Instant getCreatedAt() { return createdAt; }
	public Instant getUpdatedAt() { return updatedAt; }
}
