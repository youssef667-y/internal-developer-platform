package com.example.minipaas.provider.database;

import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;

/**
 * Creates and deletes managed databases (ADR 0021), next to {@code ComputeProvider}. Every
 * operation is idempotent and does at most one slow step per call; the reconciler calls again
 * while AWS works.
 */
public interface DatabaseProvider {

	/**
	 * A provider for a platform without add-on infrastructure: every call fails with
	 * {@code reason}, which the add-on then shows.
	 */
	static DatabaseProvider unavailable(String reason) {
		return new DatabaseProvider() {
			@Override
			public DatabaseState ensureDatabase(DatabaseSpec spec, boolean createInstance) {
				throw new ProviderFailure(ProviderOperation.ENSURE_DATABASE, reason);
			}

			@Override
			public boolean deleteDatabase(DatabaseSpec spec, String finalSnapshotName) {
				throw new ProviderFailure(ProviderOperation.DELETE_DATABASE, reason);
			}
		};
	}

	/**
	 * Creates whatever is missing: the credentials, the security groups, and, when
	 * {@code createInstance} is true, the instance itself. Once the instance is available, writes
	 * the connection string and reports {@code AVAILABLE} with the references services need.
	 * Never changes or replaces an instance that exists.
	 *
	 * @param createInstance false once the database has been available: a missing instance is then
	 *                       reported as {@code ABSENT}, never recreated empty
	 */
	DatabaseState ensureDatabase(DatabaseSpec spec, boolean createInstance);

	/**
	 * Deletes the database, keeping a final snapshot named {@code finalSnapshotName}, then its
	 * security groups and credentials.
	 *
	 * @return true once nothing of the add-on is left but the snapshot; false to be called again
	 */
	boolean deleteDatabase(DatabaseSpec spec, String finalSnapshotName);
}
