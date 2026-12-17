package com.example.minipaas.service;

import java.util.UUID;

/**
 * @param revisionId the revision to go back to; when null, the revision of the most recent
 *                   successful deployment other than the desired one
 */
public record RollbackRequest(UUID revisionId) {

	static final RollbackRequest PREVIOUS = new RollbackRequest(null);
}
