package com.example.minipaas.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A managed add-on of an application: for now a PostgreSQL database, one RDS instance each
 * (ADR 0021). The reconciler records references to what it created, never a credential.
 */
@Entity
@Table(name = "addons")
public class Addon {

	public static final String TYPE_POSTGRES = "postgres";
	public static final String PLAN_SMALL = "small";

	/**
	 * Lowercase letters, digits and single hyphens, starting with a letter: the name goes into
	 * AWS identifiers (RDS allows no double hyphen), at most {@link #MAX_NAME_LENGTH} characters.
	 */
	public static final Pattern NAME = Pattern.compile("[a-z](-?[a-z0-9])*");
	public static final int MAX_NAME_LENGTH = 40;

	private static final DateTimeFormatter SNAPSHOT_TIME =
			DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);

	@Id
	private UUID id;

	@Column(name = "tenant_id", nullable = false)
	private UUID tenantId;

	@Column(name = "application_id", nullable = false)
	private UUID applicationId;

	@Column(nullable = false, length = 100)
	private String name;

	@Column(nullable = false, length = 30)
	private String type;

	@Column(nullable = false, length = 30)
	private String plan;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 30)
	private AddonStatus status;

	@Column(name = "endpoint")
	private String endpoint;

	@Column(name = "connection_secret_ref")
	private String connectionSecretRef;

	@Column(name = "client_security_group_ref")
	private String clientSecurityGroupRef;

	@Column(name = "available_at")
	private Instant availableAt;

	@Column(name = "final_snapshot_name")
	private String finalSnapshotName;

	@Column(name = "last_error")
	private String lastError;

	/** Lease expiry or retry time, written only by the lease queries in {@link AddonRepository}. */
	@Column(name = "locked_until", insertable = false, updatable = false)
	private Instant lockedUntil;

	@Version
	@Column(nullable = false)
	private Long version;

	@Column(name = "created_at", nullable = false)
	private Instant createdAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	protected Addon() {
	}

	public Addon(UUID tenantId, UUID applicationId, String name, String type, String plan) {
		if (name == null || name.length() > MAX_NAME_LENGTH || !NAME.matcher(name).matches()) {
			throw new IllegalArgumentException("invalid add-on name: " + name);
		}
		this.id = UUID.randomUUID();
		this.tenantId = tenantId;
		this.applicationId = applicationId;
		this.name = name;
		this.type = type;
		this.plan = plan;
		this.status = AddonStatus.CREATING;
		this.createdAt = Instant.now();
		this.updatedAt = this.createdAt;
	}

	/**
	 * The name of the add-on's AWS resources: readable, and unique because it carries part of the
	 * id, so that an add-on can be recreated under the same name while the old one is deleted.
	 */
	public String resourceName() {
		return "paas-" + name + "-" + id.toString().replace("-", "").substring(0, 12);
	}

	/** The final snapshot's name for a deletion requested at {@code at}. */
	public String finalSnapshotNameAt(Instant at) {
		return resourceName() + "-final-" + SNAPSHOT_TIME.format(at);
	}

	public boolean isDeletingOrDeleted() {
		return status == AddonStatus.DELETING || status == AddonStatus.DELETED;
	}

	/** Whether the database ever existed: from then on, a missing instance means lost data. */
	public boolean wasAvailable() {
		return availableAt != null;
	}

	/** Whether services can be wired to it: everything they need has been recorded. */
	public boolean isWirable() {
		return connectionSecretRef != null && clientSecurityGroupRef != null;
	}

	/** Records that the provider is still creating the database. */
	public void markCreating() {
		if (isDeletingOrDeleted() || (status == AddonStatus.CREATING && lastError == null)) {
			return;
		}
		this.status = AddonStatus.CREATING;
		this.lastError = null;
		this.updatedAt = Instant.now();
	}

	/** Records the database's references once it is available. */
	public void markAvailable(String endpoint, String connectionSecretRef, String clientSecurityGroupRef, Instant now) {
		if (isDeletingOrDeleted()) {
			return;
		}
		boolean changed = status != AddonStatus.AVAILABLE || lastError != null
				|| !Objects.equals(this.endpoint, endpoint)
				|| !Objects.equals(this.connectionSecretRef, connectionSecretRef)
				|| !Objects.equals(this.clientSecurityGroupRef, clientSecurityGroupRef);
		if (!changed) {
			return;
		}
		this.status = AddonStatus.AVAILABLE;
		this.endpoint = endpoint;
		this.connectionSecretRef = connectionSecretRef;
		this.clientSecurityGroupRef = clientSecurityGroupRef;
		this.lastError = null;
		if (availableAt == null) {
			this.availableAt = now;
		}
		this.updatedAt = Instant.now();
	}

	/**
	 * Records a failure. An add-on being deleted stays {@code DELETING} so that the deletion is
	 * retried.
	 */
	public void markDegraded(String error) {
		if (Objects.equals(lastError, error) && (status == AddonStatus.DEGRADED || isDeletingOrDeleted())) {
			return;
		}
		if (status != AddonStatus.DELETED) {
			this.lastError = error;
			if (!isDeletingOrDeleted()) {
				this.status = AddonStatus.DEGRADED;
			}
			this.updatedAt = Instant.now();
		}
	}

	/** Requests deletion with a final snapshot of the given name. */
	public void markDeleting(String finalSnapshotName) {
		if (isDeletingOrDeleted()) {
			return;
		}
		if (finalSnapshotName == null || finalSnapshotName.isBlank()) {
			throw new IllegalArgumentException("a final snapshot name is required");
		}
		this.status = AddonStatus.DELETING;
		this.finalSnapshotName = finalSnapshotName;
		this.updatedAt = Instant.now();
	}

	public void markDeleted() {
		if (status == AddonStatus.DELETED) {
			return;
		}
		this.status = AddonStatus.DELETED;
		this.endpoint = null;
		this.lastError = null;
		this.updatedAt = Instant.now();
	}

	public UUID getId() { return id; }
	public UUID getTenantId() { return tenantId; }
	public UUID getApplicationId() { return applicationId; }
	public String getName() { return name; }
	public String getType() { return type; }
	public String getPlan() { return plan; }
	public AddonStatus getStatus() { return status; }
	public String getEndpoint() { return endpoint; }
	public String getConnectionSecretRef() { return connectionSecretRef; }
	public String getClientSecurityGroupRef() { return clientSecurityGroupRef; }
	public Instant getAvailableAt() { return availableAt; }
	public String getFinalSnapshotName() { return finalSnapshotName; }
	public String getLastError() { return lastError; }
	public Instant getLockedUntil() { return lockedUntil; }
	public Long getVersion() { return version; }
	public Instant getCreatedAt() { return createdAt; }
	public Instant getUpdatedAt() { return updatedAt; }
}
