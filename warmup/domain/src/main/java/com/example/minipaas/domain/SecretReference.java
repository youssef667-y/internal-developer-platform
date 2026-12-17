package com.example.minipaas.domain;

import java.time.Instant;

/**
 * Where a secret's value lives, never the value itself: a Secrets Manager secret and the version
 * that a revision uses. Pinning the version makes revisions truly immutable, so rolling back to an
 * old revision also brings back the secret values it ran with.
 *
 * @param arn       full ARN of the secret, including the suffix Secrets Manager adds
 * @param versionId the secret version this revision uses
 * @param updatedAt when that version was written
 */
public record SecretReference(String arn, String versionId, Instant updatedAt) {

	public SecretReference {
		if (arn == null || arn.isBlank() || versionId == null || versionId.isBlank()) {
			throw new IllegalArgumentException("a secret reference needs an ARN and a version");
		}
	}
}
