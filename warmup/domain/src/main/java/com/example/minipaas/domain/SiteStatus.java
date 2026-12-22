package com.example.minipaas.domain;

public enum SiteStatus {
	/** The first build is uploaded; the CloudFront distribution is being created. */
	CREATING,
	/** A new build, or an older one after a rollback, is being switched to. */
	DEPLOYING,
	/** CloudFront serves the desired build, and its cache was cleared after the switch. */
	LIVE,
	/** The last attempt failed and is retried; the previous build keeps being served. */
	DEGRADED,
	/** The distribution is disabled, then deleted, then the files. */
	DELETING,
	DELETED
}
