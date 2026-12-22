package com.example.minipaas.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * One uploaded build of a static site. Its files are in S3 under
 * {@link Site#revisionPrefix(UUID, UUID)} and never change; the row is immutable too.
 */
@Entity
@Table(name = "site_revisions")
public class SiteRevision {

	@Id
	private UUID id;

	@Column(name = "site_id", nullable = false, updatable = false)
	private UUID siteId;

	@Column(nullable = false, updatable = false)
	private int number;

	@Column(name = "file_count", nullable = false, updatable = false)
	private int fileCount;

	@Column(name = "total_bytes", nullable = false, updatable = false)
	private long totalBytes;

	@Column(name = "created_by", nullable = false, updatable = false, length = 128)
	private String createdBy;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	protected SiteRevision() {
	}

	public SiteRevision(UUID id, UUID siteId, int number, int fileCount, long totalBytes, String createdBy) {
		this.id = id;
		this.siteId = siteId;
		this.number = number;
		this.fileCount = fileCount;
		this.totalBytes = totalBytes;
		this.createdBy = createdBy.length() > 128 ? createdBy.substring(0, 128) : createdBy;
		this.createdAt = Instant.now();
	}

	public UUID getId() { return id; }
	public UUID getSiteId() { return siteId; }
	public int getNumber() { return number; }
	public int getFileCount() { return fileCount; }
	public long getTotalBytes() { return totalBytes; }
	public String getCreatedBy() { return createdBy; }
	public Instant getCreatedAt() { return createdAt; }
}
