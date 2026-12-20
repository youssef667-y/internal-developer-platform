package com.example.minipaas.domain;

public enum AddonStatus {
	/** The database is being created; services that need it wait. */
	CREATING,
	AVAILABLE,
	/** Creating it failed and is retried, or it was available and is not any more. */
	DEGRADED,
	/** Being deleted, after the services that need it, with a final snapshot. */
	DELETING,
	DELETED
}
