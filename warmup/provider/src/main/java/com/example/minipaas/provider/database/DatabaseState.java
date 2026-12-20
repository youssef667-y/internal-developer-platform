package com.example.minipaas.provider.database;

/**
 * What the provider found for a database add-on. The references are set once the database is
 * available.
 */
public record DatabaseState(
		Status status,
		String endpoint,
		String connectionSecretRef,
		String clientSecurityGroupRef,
		String message) {

	public enum Status {
		/** No instance exists (not created yet, or deleted behind the platform's back). */
		ABSENT,
		CREATING,
		AVAILABLE,
		/** The instance exists but cannot serve, for example after running out of storage. */
		FAILED,
		DELETING
	}

	public static DatabaseState of(Status status, String message) {
		return new DatabaseState(status, null, null, null, message);
	}

	public static DatabaseState available(String endpoint, String connectionSecretRef, String clientSecurityGroupRef) {
		return new DatabaseState(Status.AVAILABLE, endpoint, connectionSecretRef, clientSecurityGroupRef, null);
	}
}
