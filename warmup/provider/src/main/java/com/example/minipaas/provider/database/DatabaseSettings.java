package com.example.minipaas.provider.database;

/**
 * Where and how add-on databases are created on AWS (ADR 0021).
 *
 * @param subnetGroup         the DB subnet group in the platform VPC, created by Terraform
 * @param backupRetentionDays automated backups to keep; some free-plan accounts allow only 1
 */
public record DatabaseSettings(
		String region,
		String vpcId,
		String subnetGroup,
		String instanceClass,
		int storageGb,
		String engineVersion,
		int backupRetentionDays) {

	public static final String DEFAULT_INSTANCE_CLASS = "db.t4g.micro";
	public static final int DEFAULT_STORAGE_GB = 20;
	public static final String DEFAULT_ENGINE_VERSION = "16";

	public DatabaseSettings {
		if (vpcId == null || vpcId.isBlank() || subnetGroup == null || subnetGroup.isBlank()) {
			throw new IllegalArgumentException("vpcId and subnetGroup are required");
		}
		instanceClass = instanceClass == null || instanceClass.isBlank() ? DEFAULT_INSTANCE_CLASS : instanceClass;
		storageGb = storageGb <= 0 ? DEFAULT_STORAGE_GB : storageGb;
		engineVersion = engineVersion == null || engineVersion.isBlank() ? DEFAULT_ENGINE_VERSION : engineVersion;
		if (backupRetentionDays < 0 || backupRetentionDays > 35) {
			throw new IllegalArgumentException("backupRetentionDays must be between 0 and 35");
		}
	}

	boolean hasRegion() {
		return region != null && !region.isBlank();
	}
}
