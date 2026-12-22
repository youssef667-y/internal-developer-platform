package com.example.minipaas.provider.site;

import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.provider.ProviderOperation;
import com.example.minipaas.provider.aws.AwsCalls;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.AllowedMethods;
import software.amazon.awssdk.services.cloudfront.model.CacheBehavior;
import software.amazon.awssdk.services.cloudfront.model.CacheBehaviors;
import software.amazon.awssdk.services.cloudfront.model.CachedMethods;
import software.amazon.awssdk.services.cloudfront.model.CreateDistributionWithTagsResponse;
import software.amazon.awssdk.services.cloudfront.model.CustomHeaders;
import software.amazon.awssdk.services.cloudfront.model.CustomOriginConfig;
import software.amazon.awssdk.services.cloudfront.model.DefaultCacheBehavior;
import software.amazon.awssdk.services.cloudfront.model.Distribution;
import software.amazon.awssdk.services.cloudfront.model.DistributionConfig;
import software.amazon.awssdk.services.cloudfront.model.DistributionConfigWithTags;
import software.amazon.awssdk.services.cloudfront.model.DistributionList;
import software.amazon.awssdk.services.cloudfront.model.DistributionSummary;
import software.amazon.awssdk.services.cloudfront.model.EventType;
import software.amazon.awssdk.services.cloudfront.model.FunctionAssociation;
import software.amazon.awssdk.services.cloudfront.model.FunctionAssociations;
import software.amazon.awssdk.services.cloudfront.model.GeoRestriction;
import software.amazon.awssdk.services.cloudfront.model.GeoRestrictionType;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionConfigResponse;
import software.amazon.awssdk.services.cloudfront.model.HttpVersion;
import software.amazon.awssdk.services.cloudfront.model.Invalidation;
import software.amazon.awssdk.services.cloudfront.model.InvalidationBatch;
import software.amazon.awssdk.services.cloudfront.model.LambdaFunctionAssociations;
import software.amazon.awssdk.services.cloudfront.model.Method;
import software.amazon.awssdk.services.cloudfront.model.NoSuchDistributionException;
import software.amazon.awssdk.services.cloudfront.model.Origin;
import software.amazon.awssdk.services.cloudfront.model.OriginCustomHeader;
import software.amazon.awssdk.services.cloudfront.model.OriginProtocolPolicy;
import software.amazon.awssdk.services.cloudfront.model.OriginSslProtocols;
import software.amazon.awssdk.services.cloudfront.model.Origins;
import software.amazon.awssdk.services.cloudfront.model.Paths;
import software.amazon.awssdk.services.cloudfront.model.PriceClass;
import software.amazon.awssdk.services.cloudfront.model.Restrictions;
import software.amazon.awssdk.services.cloudfront.model.S3OriginConfig;
import software.amazon.awssdk.services.cloudfront.model.SslProtocol;
import software.amazon.awssdk.services.cloudfront.model.Tag;
import software.amazon.awssdk.services.cloudfront.model.Tags;
import software.amazon.awssdk.services.cloudfront.model.TrustedKeyGroups;
import software.amazon.awssdk.services.cloudfront.model.TrustedSigners;
import software.amazon.awssdk.services.cloudfront.model.ViewerCertificate;
import software.amazon.awssdk.services.cloudfront.model.ViewerProtocolPolicy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * Static sites on S3 and CloudFront (ADR 0024).
 *
 * <ul>
 *   <li>Every build is stored once in the shared private bucket, under
 *       {@code sites/<site>/<revision>/}, and never changed.</li>
 *   <li>Every site has a distribution of its own (a {@code *.cloudfront.net} domain and HTTPS
 *       without a custom domain). Its S3 origin's path is the served build's prefix, so a deploy or
 *       a rollback is one configuration change, and the whole site switches at once.</li>
 *   <li>Once the change is deployed, the cache is invalidated once per generation (the caller
 *       reference makes the call idempotent), and only then is the site reported deployed.</li>
 *   <li>With an API, {@code /api/*} goes to the platform's load balancer with
 *       {@link SiteProvider#SERVICE_HOST_HEADER} naming the service, uncached, through a function
 *       that strips the prefix: the same two-origin pattern as the platform's own UI.</li>
 * </ul>
 *
 * <p>Distributions are tagged {@code managed-by=paas}, {@code tenant}, {@code application} and
 * {@code site}, found by the site id in their comment, and never changed unless their tags say they
 * are this site's.
 */
public class CloudFrontSiteProvider implements SiteProvider, AutoCloseable {

	static final String TAG_MANAGED_BY = "managed-by";
	static final String MANAGED_BY = "paas";
	static final String TAG_TENANT = "tenant";
	static final String TAG_APPLICATION = "application";
	static final String TAG_SITE = "site";
	static final String SITE_ORIGIN = "site";
	static final String API_ORIGIN = "api";
	static final String API_PATH = "/api/*";

	// AWS managed policies: the same ids in every account.
	static final String CACHING_OPTIMIZED = "658327ea-f89d-4fab-a63d-7e88639e58f6";
	static final String CACHING_DISABLED = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad";
	static final String ALL_VIEWER_EXCEPT_HOST = "b689b0a8-53d0-40ab-baf2-68738e2966ac";
	static final String SECURITY_HEADERS = "67f7725c-6f97-4210-82d7-5512b31e9d03";

	private static final String DEPLOYED = "Deployed";
	private static final String INVALIDATION_DONE = "Completed";
	private static final int MAX_COMMENT = 128;

	private final S3Client s3;
	private final CloudFrontClient cloudFront;
	private final SiteSettings settings;

	/** Builds the clients from the default credential chain. CloudFront is a global service. */
	public static CloudFrontSiteProvider forSettings(SiteSettings settings) {
		S3Client s3 = S3Client.builder()
				.region(Region.of(settings.region()))
				.overrideConfiguration(AwsCalls::configure)
				.build();
		CloudFrontClient cloudFront = CloudFrontClient.builder()
				.region(Region.AWS_GLOBAL)
				.overrideConfiguration(AwsCalls::configure)
				.build();
		return new CloudFrontSiteProvider(s3, cloudFront, settings);
	}

	public CloudFrontSiteProvider(S3Client s3, CloudFrontClient cloudFront, SiteSettings settings) {
		this.s3 = s3;
		this.cloudFront = cloudFront;
		this.settings = settings;
	}

	@Override
	public void uploadRevision(UUID siteId, UUID revisionId, List<SiteFile> files) {
		call(ProviderOperation.UPLOAD_SITE, () -> {
			String prefix = "sites/" + siteId + "/" + revisionId + "/";
			deletePrefix(prefix);
			for (SiteFile file : files) {
				s3.putObject(put -> put.bucket(settings.bucket())
								.key(prefix + file.path())
								.contentType(file.contentType())
								.cacheControl(file.cacheControl()),
						RequestBody.fromBytes(file.content()));
			}
			return null;
		});
	}

	@Override
	public SiteState ensureSite(SiteSpec spec) {
		ProviderOperation operation = ProviderOperation.ENSURE_SITE;
		return call(operation, () -> {
			Optional<Distribution> found = findDistribution(spec);
			if (found.isEmpty()) {
				CreateDistributionWithTagsResponse created = cloudFront.createDistributionWithTags(create -> create
						.distributionConfigWithTags(DistributionConfigWithTags.builder()
								.distributionConfig(newConfig(spec))
								.tags(Tags.builder().items(tags(spec)).build())
								.build()));
				Distribution distribution = created.distribution();
				return SiteState.progressing(distribution.id(), distribution.domainName(), "creating the distribution");
			}
			Distribution distribution = found.get();
			requireOwned(spec, distribution.arn(), operation);

			GetDistributionConfigResponse current = cloudFront.getDistributionConfig(get -> get.id(distribution.id()));
			DistributionConfig desired = applyTo(current.distributionConfig(), spec);
			if (!Fingerprint.of(current.distributionConfig()).equals(Fingerprint.of(desired))) {
				cloudFront.updateDistribution(update -> update.id(distribution.id())
						.ifMatch(current.eTag())
						.distributionConfig(desired));
				return SiteState.progressing(distribution.id(), distribution.domainName(), "switching to the new build");
			}
			if (!DEPLOYED.equals(distribution.status())) {
				return SiteState.progressing(distribution.id(), distribution.domainName(), "CloudFront is deploying");
			}
			Invalidation invalidation = cloudFront.createInvalidation(create -> create
					.distributionId(distribution.id())
					.invalidationBatch(InvalidationBatch.builder()
							.callerReference(spec.siteId() + "-generation-" + spec.generation())
							.paths(Paths.builder().quantity(1).items("/*").build())
							.build()))
					.invalidation();
			if (!INVALIDATION_DONE.equals(invalidation.status())) {
				return SiteState.progressing(distribution.id(), distribution.domainName(), "clearing the cache");
			}
			return SiteState.deployed(distribution.id(), distribution.domainName());
		});
	}

	@Override
	public boolean deleteSite(SiteSpec spec) {
		ProviderOperation operation = ProviderOperation.DELETE_SITE;
		return call(operation, () -> {
			Optional<Distribution> found = findDistribution(spec);
			if (found.isPresent()) {
				Distribution distribution = found.get();
				requireOwned(spec, distribution.arn(), operation);
				GetDistributionConfigResponse current = cloudFront.getDistributionConfig(get -> get.id(distribution.id()));
				if (Boolean.TRUE.equals(current.distributionConfig().enabled())) {
					cloudFront.updateDistribution(update -> update.id(distribution.id())
							.ifMatch(current.eTag())
							.distributionConfig(current.distributionConfig().toBuilder().enabled(false).build()));
					return false;
				}
				if (!DEPLOYED.equals(distribution.status())) {
					return false;
				}
				cloudFront.deleteDistribution(delete -> delete.id(distribution.id()).ifMatch(current.eTag()));
			}
			return deletePrefix("sites/" + spec.siteId() + "/");
		});
	}

	@Override
	public void close() {
		s3.close();
		cloudFront.close();
	}

	/**
	 * The comment starts with this marker; it is how a site's distribution is found when its id was
	 * not recorded, for example after a crash between creating it and recording it.
	 */
	/**
	 * A new behaviour, with explicit values for what CloudFront otherwise fills in itself on
	 * creation but requires in every update ("The parameter SmoothStreaming flag is missing").
	 */
	private static CacheBehavior.Builder newCacheBehavior() {
		return CacheBehavior.builder()
				.smoothStreaming(false)
				.fieldLevelEncryptionId("")
				.trustedSigners(TrustedSigners.builder().enabled(false).quantity(0).build())
				.trustedKeyGroups(TrustedKeyGroups.builder().enabled(false).quantity(0).build())
				.lambdaFunctionAssociations(LambdaFunctionAssociations.builder().quantity(0).build());
	}

	private static DefaultCacheBehavior.Builder newDefaultCacheBehavior() {
		return DefaultCacheBehavior.builder()
				.smoothStreaming(false)
				.fieldLevelEncryptionId("")
				.trustedSigners(TrustedSigners.builder().enabled(false).quantity(0).build())
				.trustedKeyGroups(TrustedKeyGroups.builder().enabled(false).quantity(0).build())
				.lambdaFunctionAssociations(LambdaFunctionAssociations.builder().quantity(0).build());
	}

	/** An origin's current settings to change, or explicit defaults for a new one. */
	private static Origin.Builder startFrom(Origin current) {
		return current == null ? Origin.builder().connectionAttempts(3).connectionTimeout(10) : current.toBuilder();
	}

	static String marker(UUID siteId) {
		return "paas-site:" + siteId;
	}

	/** The distribution's configuration for a new site. */
	DistributionConfig newConfig(SiteSpec spec) {
		return applyTo(DistributionConfig.builder()
				.callerReference(spec.siteId() + "-" + System.currentTimeMillis())
				.priceClass(PriceClass.PRICE_CLASS_100)
				.httpVersion(HttpVersion.HTTP2_AND3)
				.isIPV6Enabled(true)
				.viewerCertificate(ViewerCertificate.builder().cloudFrontDefaultCertificate(true).build())
				.restrictions(Restrictions.builder()
						.geoRestriction(GeoRestriction.builder().restrictionType(GeoRestrictionType.NONE).quantity(0).build())
						.build())
				.build(), spec);
	}

	/**
	 * The parts of a configuration the platform decides, written over {@code base}: everything else
	 * (the caller reference, the certificate, the defaults CloudFront filled in) is kept as it is.
	 * Origins and behaviours start from their current versions for the same reason: CloudFront
	 * fills in defaults on creation (timeouts, connection attempts) that it then requires on every
	 * update.
	 */
	DistributionConfig applyTo(DistributionConfig base, SiteSpec spec) {
		Map<String, Origin> currentOrigins = base.origins() == null || base.origins().items() == null ? Map.of()
				: base.origins().items().stream().collect(Collectors.toMap(Origin::id, origin -> origin, (a, b) -> a));
		List<Origin> origins = new ArrayList<>();
		origins.add(startFrom(currentOrigins.get(SITE_ORIGIN))
				.id(SITE_ORIGIN)
				.domainName(settings.bucketDomainName())
				.originPath("/sites/" + spec.siteId() + "/" + spec.revisionId())
				.s3OriginConfig(S3OriginConfig.builder().originAccessIdentity("").build())
				.originAccessControlId(settings.originAccessControlId())
				.customHeaders(CustomHeaders.builder().quantity(0).build())
				.build());
		List<CacheBehavior> behaviors = new ArrayList<>();
		if (spec.apiHost() != null) {
			Origin currentApi = currentOrigins.get(API_ORIGIN);
			origins.add(startFrom(currentApi)
					.id(API_ORIGIN)
					.domainName(settings.albDnsName())
					.originPath("")
					.customOriginConfig((currentApi == null || currentApi.customOriginConfig() == null
							? CustomOriginConfig.builder() : currentApi.customOriginConfig().toBuilder())
							.originReadTimeout(30)
							.originKeepaliveTimeout(5)
							.httpPort(80)
							.httpsPort(443)
							// The ALB has no certificate without a custom domain, as for the platform's UI.
							.originProtocolPolicy(OriginProtocolPolicy.HTTP_ONLY)
							.originSslProtocols(OriginSslProtocols.builder().quantity(1).items(SslProtocol.TLS_V1_2).build())
							.build())
					.customHeaders(CustomHeaders.builder()
							.quantity(1)
							.items(OriginCustomHeader.builder()
									.headerName(SERVICE_HOST_HEADER)
									.headerValue(spec.apiHost())
									.build())
							.build())
					.build());
			CacheBehavior currentBehavior = base.cacheBehaviors() == null || base.cacheBehaviors().items() == null ? null
					: base.cacheBehaviors().items().stream()
							.filter(behavior -> API_PATH.equals(behavior.pathPattern()))
							.findFirst()
							.orElse(null);
			behaviors.add((currentBehavior == null ? newCacheBehavior() : currentBehavior.toBuilder())
					.pathPattern(API_PATH)
					.targetOriginId(API_ORIGIN)
					.viewerProtocolPolicy(ViewerProtocolPolicy.HTTPS_ONLY)
					.allowedMethods(methods(List.of(Method.GET, Method.HEAD, Method.OPTIONS, Method.PUT, Method.POST,
							Method.PATCH, Method.DELETE)))
					.compress(true)
					.cachePolicyId(CACHING_DISABLED)
					.originRequestPolicyId(ALL_VIEWER_EXCEPT_HOST)
					.responseHeadersPolicyId(SECURITY_HEADERS)
					.functionAssociations(viewerRequest(settings.apiFunctionArn()))
					.build());
		}
		return base.toBuilder()
				.comment(comment(spec))
				.enabled(true)
				.defaultRootObject("index.html")
				.origins(Origins.builder().quantity(origins.size()).items(origins).build())
				.defaultCacheBehavior((base.defaultCacheBehavior() == null
						? newDefaultCacheBehavior() : base.defaultCacheBehavior().toBuilder())
						.targetOriginId(SITE_ORIGIN)
						.viewerProtocolPolicy(ViewerProtocolPolicy.REDIRECT_TO_HTTPS)
						.allowedMethods(methods(List.of(Method.GET, Method.HEAD)))
						.compress(true)
						.cachePolicyId(CACHING_OPTIMIZED)
						.responseHeadersPolicyId(SECURITY_HEADERS)
						.functionAssociations(viewerRequest(settings.spaFunctionArn()))
						.build())
				.cacheBehaviors(behaviors.isEmpty()
						? CacheBehaviors.builder().quantity(0).build()
						: CacheBehaviors.builder().quantity(behaviors.size()).items(behaviors).build())
				.build();
	}

	private Optional<Distribution> findDistribution(SiteSpec spec) {
		if (spec.distributionId() != null) {
			try {
				return Optional.of(cloudFront.getDistribution(get -> get.id(spec.distributionId())).distribution());
			} catch (NoSuchDistributionException gone) {
				// Deleted outside the platform: look for another one with the site's marker below.
			}
		}
		String marker = marker(spec.siteId());
		String next = null;
		do {
			String page = next;
			DistributionList list = cloudFront.listDistributions(request -> request.marker(page).maxItems("100"))
					.distributionList();
			for (DistributionSummary summary : list.items()) {
				if (summary.comment() != null && summary.comment().startsWith(marker)) {
					return Optional.of(cloudFront.getDistribution(get -> get.id(summary.id())).distribution());
				}
			}
			next = Boolean.TRUE.equals(list.isTruncated()) ? list.nextMarker() : null;
		} while (next != null);
		return Optional.empty();
	}

	private void requireOwned(SiteSpec spec, String arn, ProviderOperation operation) {
		Map<String, String> tags = cloudFront.listTagsForResource(list -> list.resource(arn)).tags().items().stream()
				.collect(Collectors.toMap(Tag::key, Tag::value, (first, second) -> second));
		if (!MANAGED_BY.equals(tags.get(TAG_MANAGED_BY)) || !spec.siteId().toString().equals(tags.get(TAG_SITE))) {
			throw new ProviderFailure(operation, "the distribution carrying site " + spec.siteId()
					+ "'s marker is not tagged as managed by the platform for it");
		}
	}

	/** Deletes every object under the prefix; true once none is left. */
	private boolean deletePrefix(String prefix) {
		ListObjectsV2Response listing;
		do {
			listing = s3.listObjectsV2(list -> list.bucket(settings.bucket()).prefix(prefix).maxKeys(1000));
			if (listing.contents().isEmpty()) {
				return true;
			}
			List<ObjectIdentifier> keys = listing.contents().stream()
					.map(S3Object::key)
					.map(key -> ObjectIdentifier.builder().key(key).build())
					.toList();
			s3.deleteObjects(delete -> delete.bucket(settings.bucket())
					.delete(Delete.builder().objects(keys).quiet(true).build()));
		} while (Boolean.TRUE.equals(listing.isTruncated()));
		return s3.listObjectsV2(list -> list.bucket(settings.bucket()).prefix(prefix).maxKeys(1)).contents().isEmpty();
	}

	private static String comment(SiteSpec spec) {
		String comment = marker(spec.siteId()) + " " + spec.name();
		return comment.length() > MAX_COMMENT ? comment.substring(0, MAX_COMMENT) : comment;
	}

	private static List<Tag> tags(SiteSpec spec) {
		return List.of(
				Tag.builder().key(TAG_MANAGED_BY).value(MANAGED_BY).build(),
				Tag.builder().key(TAG_TENANT).value(spec.tenantId().toString()).build(),
				Tag.builder().key(TAG_APPLICATION).value(spec.applicationId().toString()).build(),
				Tag.builder().key(TAG_SITE).value(spec.siteId().toString()).build());
	}

	private static AllowedMethods methods(List<Method> allowed) {
		return AllowedMethods.builder()
				.quantity(allowed.size())
				.items(allowed)
				.cachedMethods(CachedMethods.builder().quantity(2).items(Method.GET, Method.HEAD).build())
				.build();
	}

	private static FunctionAssociations viewerRequest(String functionArn) {
		return FunctionAssociations.builder()
				.quantity(1)
				.items(FunctionAssociation.builder().functionARN(functionArn).eventType(EventType.VIEWER_REQUEST).build())
				.build();
	}

	private static <T> T call(ProviderOperation operation, Supplier<T> action) {
		try {
			return action.get();
		} catch (SdkException exception) {
			throw new ProviderFailure(operation, AwsCalls.errorMessage(exception), exception);
		}
	}

	/**
	 * The parts of a configuration the platform decides, compared field by field: AWS fills in
	 * defaults that a whole-object comparison would see as differences.
	 */
	record Fingerprint(
			boolean enabled,
			String comment,
			String siteDomain,
			String sitePath,
			String accessControl,
			String spaFunction,
			String apiDomain,
			String apiHost,
			String apiFunction) {

		static Fingerprint of(DistributionConfig config) {
			Origin site = origin(config, SITE_ORIGIN);
			Origin api = origin(config, API_ORIGIN);
			CacheBehavior apiBehavior = config.cacheBehaviors() == null || config.cacheBehaviors().items() == null
					? null
					: config.cacheBehaviors().items().stream()
							.filter(behavior -> API_PATH.equals(behavior.pathPattern()))
							.findFirst()
							.orElse(null);
			return new Fingerprint(
					Boolean.TRUE.equals(config.enabled()),
					config.comment(),
					site == null ? null : site.domainName(),
					site == null ? null : site.originPath(),
					site == null ? null : site.originAccessControlId(),
					function(config.defaultCacheBehavior() == null ? null : config.defaultCacheBehavior().functionAssociations()),
					api == null ? null : api.domainName(),
					api == null || api.customHeaders() == null || api.customHeaders().items() == null ? null
							: api.customHeaders().items().stream()
									.filter(header -> SERVICE_HOST_HEADER.equalsIgnoreCase(header.headerName()))
									.map(OriginCustomHeader::headerValue)
									.findFirst()
									.orElse(null),
					apiBehavior == null ? null : function(apiBehavior.functionAssociations()));
		}

		private static Origin origin(DistributionConfig config, String id) {
			if (config.origins() == null || config.origins().items() == null) {
				return null;
			}
			return config.origins().items().stream().filter(origin -> id.equals(origin.id())).findFirst().orElse(null);
		}

		private static String function(FunctionAssociations associations) {
			if (associations == null || associations.items() == null) {
				return null;
			}
			return associations.items().stream()
					.filter(association -> association.eventType() == EventType.VIEWER_REQUEST)
					.map(FunctionAssociation::functionARN)
					.filter(Objects::nonNull)
					.findFirst()
					.orElse(null);
		}
	}
}
