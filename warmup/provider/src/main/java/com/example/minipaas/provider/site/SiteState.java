package com.example.minipaas.provider.site;

/**
 * What the provider found for a static site.
 *
 * @param distributionId the site's distribution, once it exists
 * @param domainName     its CloudFront domain, such as {@code d111111abcdef8.cloudfront.net}
 */
public record SiteState(Status status, String distributionId, String domainName, String message) {

	public enum Status {
		/** Created or changed, and CloudFront is still deploying it or invalidating the cache. */
		PROGRESSING,
		/** Serving the spec's build everywhere, with the cache invalidated after the switch. */
		DEPLOYED
	}

	public static SiteState progressing(String distributionId, String domainName, String message) {
		return new SiteState(Status.PROGRESSING, distributionId, domainName, message);
	}

	public static SiteState deployed(String distributionId, String domainName) {
		return new SiteState(Status.DEPLOYED, distributionId, domainName, null);
	}
}
