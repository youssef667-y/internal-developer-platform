package com.example.minipaas.provider.site;

/**
 * Where static sites live, created by Terraform (infra/modules/sites).
 *
 * @param region                the bucket's region
 * @param bucket                the private bucket holding every site's builds
 * @param originAccessControlId the origin access control CloudFront signs S3 requests with
 * @param spaFunctionArn        the CloudFront Function serving index.html for app routes
 * @param apiFunctionArn        the CloudFront Function stripping the /api prefix
 * @param albDnsName            the load balancer /api/* goes to
 */
public record SiteSettings(
		String region,
		String bucket,
		String originAccessControlId,
		String spaFunctionArn,
		String apiFunctionArn,
		String albDnsName) {

	public SiteSettings {
		require(region, "region");
		require(bucket, "bucket");
		require(originAccessControlId, "originAccessControlId");
		require(spaFunctionArn, "spaFunctionArn");
		require(apiFunctionArn, "apiFunctionArn");
		require(albDnsName, "albDnsName");
	}

	/** The bucket's regional endpoint, as CloudFront origins name it. */
	public String bucketDomainName() {
		return bucket + ".s3." + region + ".amazonaws.com";
	}

	private static void require(String value, String name) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException("site setting " + name + " is required");
		}
	}
}
