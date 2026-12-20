package com.example.minipaas.provider.database;

import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * In-memory database provider for local runs and tests. It models what matters to the
 * reconciler about RDS: creation and deletion that take several calls, an instance that ends up
 * failed, an instance deleted behind the platform's back, and a final snapshot on every delete.
 * By default creation and deletion complete at once.
 *
 * <p>For local demos, {@code provider.fake.database-create-observations} makes creation take
 * that many reconciler passes.
 */
public class FakeDatabaseProvider implements DatabaseProvider {

	private static final String ALPHANUMERIC = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

	private final SecureRandom random = new SecureRandom();
	private final Map<UUID, FakeDatabase> databases = new HashMap<>();
	private final Map<UUID, String> connectionStrings = new HashMap<>();
	private final Map<UUID, Integer> instancesCreated = new HashMap<>();
	private final List<String> snapshots = new ArrayList<>();
	private final Map<ProviderOperation, Integer> failuresRemaining = new EnumMap<>(ProviderOperation.class);
	private int createObservations;
	private int deleteObservations;
	private String nextCreationFailure;

	@Override
	public synchronized DatabaseState ensureDatabase(DatabaseSpec spec, boolean createInstance) {
		failIfConfigured(ProviderOperation.ENSURE_DATABASE);
		FakeDatabase database = databases.get(spec.addonId());
		if (database == null) {
			if (!createInstance) {
				return DatabaseState.of(DatabaseState.Status.ABSENT, "instance " + spec.resourceName() + " not found");
			}
			database = new FakeDatabase();
			database.observesUntilAvailable = createObservations;
			database.failure = nextCreationFailure;
			nextCreationFailure = null;
			database.password = password();
			databases.put(spec.addonId(), database);
			instancesCreated.merge(spec.addonId(), 1, Integer::sum);
		}
		if (database.deleting) {
			return DatabaseState.of(DatabaseState.Status.DELETING, null);
		}
		if (database.observesUntilAvailable > 0) {
			database.observesUntilAvailable--;
			return DatabaseState.of(DatabaseState.Status.CREATING, null);
		}
		if (database.failure != null) {
			return DatabaseState.of(DatabaseState.Status.FAILED, database.failure);
		}
		String host = spec.resourceName() + ".fake-rds.local";
		connectionStrings.put(spec.addonId(), "postgresql://app:" + database.password + "@" + host + ":5432/"
				+ spec.databaseName() + "?sslmode=require");
		return DatabaseState.available(host + ":5432",
				"fake:secret:paas/" + spec.tenantId() + "/addons/" + spec.addonId() + ":url::",
				"sg-fake-" + spec.addonId().toString().substring(0, 8));
	}

	@Override
	public synchronized boolean deleteDatabase(DatabaseSpec spec, String finalSnapshotName) {
		failIfConfigured(ProviderOperation.DELETE_DATABASE);
		FakeDatabase database = databases.get(spec.addonId());
		if (database == null) {
			connectionStrings.remove(spec.addonId());
			return true;
		}
		if (!database.deleting) {
			database.deleting = true;
			database.observesUntilDeleted = deleteObservations;
			snapshots.add(finalSnapshotName);
		}
		if (database.observesUntilDeleted > 0) {
			database.observesUntilDeleted--;
			return false;
		}
		databases.remove(spec.addonId());
		connectionStrings.remove(spec.addonId());
		return true;
	}

	/** Creation takes this many calls of {@link #ensureDatabase} before the database is available. */
	public synchronized void setCreateObservations(int observations) {
		this.createObservations = Math.max(0, observations);
	}

	/** Deletion takes this many calls of {@link #deleteDatabase} after the first. */
	public synchronized void setDeleteObservations(int observations) {
		this.deleteObservations = Math.max(0, observations);
	}

	/** The next instance created ends up failed with this message instead of available. */
	public synchronized void failNextCreation(String message) {
		this.nextCreationFailure = message;
	}

	/** The next {@code times} calls of the operation throw. */
	public synchronized void failNext(ProviderOperation operation, int times) {
		failuresRemaining.put(operation, times);
	}

	/** Deletes the instance as if someone did it by hand in the console, without a snapshot. */
	public synchronized void loseInstance(UUID addonId) {
		databases.remove(addonId);
	}

	public synchronized boolean exists(UUID addonId) {
		return databases.containsKey(addonId);
	}

	public synchronized int instancesCreated(UUID addonId) {
		return instancesCreated.getOrDefault(addonId, 0);
	}

	/** The connection string a service would receive, as stored in the fake secret. */
	public synchronized String connectionString(UUID addonId) {
		return connectionStrings.get(addonId);
	}

	public synchronized List<String> snapshots() {
		return List.copyOf(snapshots);
	}

	private void failIfConfigured(ProviderOperation operation) {
		Integer remaining = failuresRemaining.get(operation);
		if (remaining != null && remaining > 0) {
			failuresRemaining.put(operation, remaining - 1);
			throw new ProviderFailure(operation);
		}
	}

	private String password() {
		StringBuilder password = new StringBuilder(32);
		for (int i = 0; i < 32; i++) {
			password.append(ALPHANUMERIC.charAt(random.nextInt(ALPHANUMERIC.length())));
		}
		return password.toString();
	}

	private static final class FakeDatabase {
		private int observesUntilAvailable;
		private int observesUntilDeleted;
		private boolean deleting;
		private String failure;
		private String password;
	}
}
