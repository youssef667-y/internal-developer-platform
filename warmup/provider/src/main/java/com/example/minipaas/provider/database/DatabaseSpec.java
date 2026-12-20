package com.example.minipaas.provider.database;

import java.util.UUID;

/**
 * What the platform wants of one database add-on.
 *
 * @param resourceName the name of its AWS resources, unique per add-on (see {@code Addon.resourceName()})
 * @param plan         the size; only {@code small} exists
 */
public record DatabaseSpec(
		UUID addonId,
		UUID tenantId,
		UUID applicationId,
		String name,
		String resourceName,
		String plan) {

	public DatabaseSpec {
		if (addonId == null || tenantId == null || applicationId == null) {
			throw new IllegalArgumentException("addonId, tenantId and applicationId are required");
		}
		if (name == null || name.isBlank() || resourceName == null || resourceName.isBlank()) {
			throw new IllegalArgumentException("name and resourceName are required");
		}
	}

	/**
	 * The database created inside the instance: {@code app_} and the add-on's name, as a SQL
	 * identifier. The prefix matters: RDS refuses names it reserves, such as {@code db}, which is
	 * the name most teams choose for their first database.
	 */
	public String databaseName() {
		return "app_" + name.replace('-', '_');
	}
}
