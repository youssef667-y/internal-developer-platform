package com.example.minipaas.provider.site;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import com.example.minipaas.provider.ProviderFailure;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.CreateDistributionWithTagsRequest;
import software.amazon.awssdk.services.cloudfront.model.CreateDistributionWithTagsResponse;
import software.amazon.awssdk.services.cloudfront.model.CreateInvalidationRequest;
import software.amazon.awssdk.services.cloudfront.model.CreateInvalidationResponse;
import software.amazon.awssdk.services.cloudfront.model.DeleteDistributionRequest;
import software.amazon.awssdk.services.cloudfront.model.DeleteDistributionResponse;
import software.amazon.awssdk.services.cloudfront.model.Distribution;
import software.amazon.awssdk.services.cloudfront.model.DistributionConfig;
import software.amazon.awssdk.services.cloudfront.model.DistributionList;
import software.amazon.awssdk.services.cloudfront.model.DistributionSummary;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionConfigRequest;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionConfigResponse;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionRequest;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionResponse;
import software.amazon.awssdk.services.cloudfront.model.Invalidation;
import software.amazon.awssdk.services.cloudfront.model.ListDistributionsRequest;
import software.amazon.awssdk.services.cloudfront.model.ListDistributionsResponse;
import software.amazon.awssdk.services.cloudfront.model.ListTagsForResourceRequest;
import software.amazon.awssdk.services.cloudfront.model.ListTagsForResourceResponse;
import software.amazon.awssdk.services.cloudfront.model.NoSuchDistributionException;
import software.amazon.awssdk.services.cloudfront.model.Origin;
import software.amazon.awssdk.services.cloudfront.model.Tag;
import software.amazon.awssdk.services.cloudfront.model.Tags;
import software.amazon.awssdk.services.cloudfront.model.UpdateDistributionRequest;
import software.amazon.awssdk.services.cloudfront.model.UpdateDistributionResponse;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * The S3 and CloudFront calls of a static site's life, against an in-memory model of both: one
 * distribution with a status, an ETag and tags, and a bucket of keys.
 */
class CloudFrontSiteProviderTest {

	private static final UUID SITE = UUID.fromString("5a5a5a5a-0000-0000-0000-000000000001");
	private static final UUID TENANT = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
	private static final UUID APP = UUID.fromString("00000000-0000-0000-0000-0000000000bb");
	private static final UUID REV1 = UUID.fromString("00000000-0000-0000-0000-000000000101");
	private static final UUID REV2 = UUID.fromString("00000000-0000-0000-0000-000000000102");
	private static final SiteSettings SETTINGS = new SiteSettings("eu-north-1", "sites-bucket", "oac-1",
			"arn:aws:cloudfront::000000000000:function/spa", "arn:aws:cloudfront::000000000000:function/api",
			"alb-1.eu-north-1.elb.amazonaws.com");

	private S3Client s3;
	private CloudFrontClient cloudFront;
	private CloudFrontSiteProvider provider;

	private final Map<String, String> objects = new TreeMap<>();
	private final List<String> invalidations = new ArrayList<>();
	private DistributionConfig config;
	private String status;
	private int etag;
	private List<Tag> tags;
	private boolean deleted;

	/** Default methods (the Consumer overloads) run for real and land on the stubs below. */
	private static final Answer<Object> REAL_DEFAULT_METHODS = invocation -> invocation.getMethod().isDefault()
			&& invocation.getMethod().getParameterTypes().length >= 1
			&& java.util.function.Consumer.class.equals(invocation.getMethod().getParameterTypes()[0])
			? invocation.callRealMethod()
			: RETURNS_DEFAULTS.answer(invocation);

	@BeforeEach
	void setUp() {
		s3 = mock(S3Client.class, withSettings().defaultAnswer(REAL_DEFAULT_METHODS));
		cloudFront = mock(CloudFrontClient.class, withSettings().defaultAnswer(REAL_DEFAULT_METHODS));
		provider = new CloudFrontSiteProvider(s3, cloudFront, SETTINGS);

		when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(invocation -> {
			PutObjectRequest request = invocation.getArgument(0);
			objects.put(request.key(), request.contentType() + "|" + request.cacheControl());
			return PutObjectResponse.builder().build();
		});
		when(s3.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(invocation -> {
			ListObjectsV2Request request = invocation.getArgument(0);
			List<S3Object> found = objects.keySet().stream().filter(key -> key.startsWith(request.prefix()))
					.map(key -> S3Object.builder().key(key).build()).toList();
			return ListObjectsV2Response.builder().contents(found).isTruncated(false).build();
		});
		when(s3.deleteObjects(any(DeleteObjectsRequest.class))).thenAnswer(invocation -> {
			DeleteObjectsRequest request = invocation.getArgument(0);
			request.delete().objects().stream().map(ObjectIdentifier::key).forEach(objects::remove);
			return DeleteObjectsResponse.builder().build();
		});

		when(cloudFront.listDistributions(any(ListDistributionsRequest.class))).thenAnswer(invocation -> {
			List<DistributionSummary> items = config == null || deleted ? List.of()
					: List.of(DistributionSummary.builder().id("E1").comment(config.comment()).build());
			return ListDistributionsResponse.builder()
					.distributionList(DistributionList.builder().items(items).isTruncated(false).build())
					.build();
		});
		when(cloudFront.getDistribution(any(GetDistributionRequest.class))).thenAnswer(invocation -> {
			if (config == null || deleted) {
				throw NoSuchDistributionException.builder().message("gone").build();
			}
			return GetDistributionResponse.builder().distribution(distribution()).build();
		});
		when(cloudFront.createDistributionWithTags(any(CreateDistributionWithTagsRequest.class))).thenAnswer(invocation -> {
			CreateDistributionWithTagsRequest request = invocation.getArgument(0);
			config = withCloudFrontDefaults(request.distributionConfigWithTags().distributionConfig());
			tags = request.distributionConfigWithTags().tags().items();
			status = "InProgress";
			etag = 1;
			return CreateDistributionWithTagsResponse.builder().distribution(distribution()).build();
		});
		when(cloudFront.listTagsForResource(any(ListTagsForResourceRequest.class))).thenAnswer(invocation ->
				ListTagsForResourceResponse.builder().tags(Tags.builder().items(tags).build()).build());
		when(cloudFront.getDistributionConfig(any(GetDistributionConfigRequest.class))).thenAnswer(invocation ->
				GetDistributionConfigResponse.builder().distributionConfig(config).eTag("E" + etag).build());
		when(cloudFront.updateDistribution(any(UpdateDistributionRequest.class))).thenAnswer(invocation -> {
			UpdateDistributionRequest request = invocation.getArgument(0);
			assertThat(request.ifMatch()).isEqualTo("E" + etag);
			rejectMissingDefaults(request.distributionConfig());
			config = withCloudFrontDefaults(request.distributionConfig());
			status = "InProgress";
			etag++;
			return UpdateDistributionResponse.builder().distribution(distribution()).build();
		});
		when(cloudFront.createInvalidation(any(CreateInvalidationRequest.class))).thenAnswer(invocation -> {
			CreateInvalidationRequest request = invocation.getArgument(0);
			String reference = request.invalidationBatch().callerReference();
			boolean known = invalidations.contains(reference);
			if (!known) {
				invalidations.add(reference);
			}
			return CreateInvalidationResponse.builder()
					.invalidation(Invalidation.builder().id("I" + invalidations.size())
							.status(known ? "Completed" : "InProgress").build())
					.build();
		});
		when(cloudFront.deleteDistribution(any(DeleteDistributionRequest.class))).thenAnswer(invocation -> {
			DeleteDistributionRequest request = invocation.getArgument(0);
			assertThat(request.ifMatch()).isEqualTo("E" + etag);
			assertThat(config.enabled()).as("only a disabled distribution can be deleted").isFalse();
			deleted = true;
			return DeleteDistributionResponse.builder().build();
		});
	}

	@Test
	void uploadsABuildUnderItsOwnPrefixReplacingWhatAFailedAttemptLeft() {
		objects.put("sites/" + SITE + "/" + REV1 + "/stale.js", "x");
		objects.put("sites/" + SITE + "/" + REV2 + "/index.html", "other build");

		provider.uploadRevision(SITE, REV1, List.of(
				file("index.html", "text/html; charset=utf-8", "no-cache"),
				file("assets/app-1a2b.js", "text/javascript; charset=utf-8", "public, max-age=31536000, immutable")));

		assertThat(objects).containsOnlyKeys(
				"sites/" + SITE + "/" + REV1 + "/index.html",
				"sites/" + SITE + "/" + REV1 + "/assets/app-1a2b.js",
				"sites/" + SITE + "/" + REV2 + "/index.html");
		assertThat(objects.get("sites/" + SITE + "/" + REV1 + "/index.html")).isEqualTo("text/html; charset=utf-8|no-cache");
	}

	@Test
	void createsTheDistributionThenReportsDeployedOnlyOnceTheCacheIsCleared() {
		SiteState created = provider.ensureSite(spec(REV1, 1, "notes-1234abcd.paas.internal"));

		assertThat(created.status()).isEqualTo(SiteState.Status.PROGRESSING);
		assertThat(created.domainName()).isEqualTo("d1.cloudfront.net");
		assertThat(config.comment()).startsWith("paas-site:" + SITE);
		assertThat(tags).extracting(Tag::key, Tag::value).contains(
				org.assertj.core.groups.Tuple.tuple("managed-by", "paas"),
				org.assertj.core.groups.Tuple.tuple("site", SITE.toString()),
				org.assertj.core.groups.Tuple.tuple("tenant", TENANT.toString()));
		Origin site = origin("site");
		assertThat(site.domainName()).isEqualTo("sites-bucket.s3.eu-north-1.amazonaws.com");
		assertThat(site.originPath()).isEqualTo("/sites/" + SITE + "/" + REV1);
		assertThat(site.originAccessControlId()).isEqualTo("oac-1");
		Origin api = origin("api");
		assertThat(api.domainName()).isEqualTo(SETTINGS.albDnsName());
		assertThat(api.customHeaders().items()).singleElement().satisfies(header -> {
			assertThat(header.headerName()).isEqualTo(SiteProvider.SERVICE_HOST_HEADER);
			assertThat(header.headerValue()).isEqualTo("notes-1234abcd.paas.internal");
		});
		assertThat(config.cacheBehaviors().items()).singleElement().satisfies(behavior -> {
			assertThat(behavior.pathPattern()).isEqualTo("/api/*");
			assertThat(behavior.cachePolicyId()).isEqualTo(CloudFrontSiteProvider.CACHING_DISABLED);
			assertThat(behavior.functionAssociations().items().get(0).functionARN()).isEqualTo(SETTINGS.apiFunctionArn());
		});
		assertThat(config.defaultCacheBehavior().functionAssociations().items().get(0).functionARN())
				.isEqualTo(SETTINGS.spaFunctionArn());

		assertThat(provider.ensureSite(spec(REV1, 1, "notes-1234abcd.paas.internal")).message())
				.isEqualTo("CloudFront is deploying");
		status = "Deployed";
		assertThat(provider.ensureSite(spec(REV1, 1, "notes-1234abcd.paas.internal")).message())
				.isEqualTo("clearing the cache");
		SiteState deployed = provider.ensureSite(spec(REV1, 1, "notes-1234abcd.paas.internal"));
		assertThat(deployed.status()).isEqualTo(SiteState.Status.DEPLOYED);
		assertThat(invalidations).containsExactly(SITE + "-generation-1");
		verify(cloudFront, never()).deleteDistribution(any(DeleteDistributionRequest.class));
	}

	@Test
	void aNewBuildIsOneConfigurationChangeThenOneInvalidation() {
		deployed(REV1, 1, null);
		assertThat(config.cacheBehaviors().quantity()).as("no API, no /api/* behaviour").isZero();
		int before = etag;

		SiteState switching = provider.ensureSite(spec(REV2, 2, null));

		assertThat(switching.message()).isEqualTo("switching to the new build");
		assertThat(etag).isEqualTo(before + 1);
		assertThat(origin("site").originPath()).isEqualTo("/sites/" + SITE + "/" + REV2);
		assertThat(config.callerReference()).as("kept from creation").startsWith(SITE + "-");
		status = "Deployed";
		provider.ensureSite(spec(REV2, 2, null));
		assertThat(provider.ensureSite(spec(REV2, 2, null)).status()).isEqualTo(SiteState.Status.DEPLOYED);
		assertThat(invalidations).containsExactly(SITE + "-generation-1", SITE + "-generation-2");

		provider.ensureSite(spec(REV2, 2, null));
		assertThat(etag).as("an unchanged site is not updated again").isEqualTo(before + 1);
	}

	@Test
	void anApiAddedLaterKeepsWhatCloudFrontFilledIn() {
		deployed(REV1, 1, null);

		SiteState adding = provider.ensureSite(spec(REV1, 1, "notes-1234abcd.paas.internal"));

		assertThat(adding.message()).isEqualTo("switching to the new build");
		assertThat(origin("site").connectionAttempts()).as("kept from creation").isEqualTo(3);
		assertThat(origin("api").customOriginConfig().originReadTimeout()).isEqualTo(30);
		assertThat(origin("api").customOriginConfig().originKeepaliveTimeout()).isEqualTo(5);
		assertThat(config.defaultCacheBehavior().smoothStreaming()).as("kept from creation").isFalse();
		assertThat(config.cacheBehaviors().items()).singleElement().satisfies(behavior -> {
			assertThat(behavior.pathPattern()).isEqualTo("/api/*");
			assertThat(behavior.smoothStreaming()).isFalse();
		});

		provider.ensureSite(spec(REV1, 1, null));
		assertThat(config.cacheBehaviors().quantity()).as("and removed when the service goes").isZero();
		assertThat(origin("api")).isNull();
	}

	@Test
	void aDistributionWithTheSitesMarkerButNotItsTagsIsNeverTouched() {
		deployed(REV1, 1, null);
		tags = List.of(Tag.builder().key("managed-by").value("someone-else").build());

		assertThatThrownBy(() -> provider.ensureSite(spec(REV2, 2, null)))
				.isInstanceOf(ProviderFailure.class)
				.hasMessageContaining("not tagged as managed by the platform");
		assertThatThrownBy(() -> provider.deleteSite(spec(REV2, 2, null))).isInstanceOf(ProviderFailure.class);
		verify(cloudFront, never()).updateDistribution(any(UpdateDistributionRequest.class));
	}

	@Test
	void deletingDisablesWaitsDeletesThenRemovesEveryBuild() {
		deployed(REV1, 1, null);
		objects.put("sites/" + SITE + "/" + REV1 + "/index.html", "x");
		objects.put("sites/" + SITE + "/" + REV2 + "/index.html", "x");
		objects.put("sites/other/" + REV1 + "/index.html", "x");

		assertThat(provider.deleteSite(spec(REV1, 1, null))).isFalse();
		assertThat(config.enabled()).isFalse();
		assertThat(provider.deleteSite(spec(REV1, 1, null))).as("still disabling").isFalse();
		status = "Deployed";
		assertThat(provider.deleteSite(spec(REV1, 1, null))).isTrue();

		assertThat(deleted).isTrue();
		assertThat(objects).containsOnlyKeys("sites/other/" + REV1 + "/index.html");
		assertThat(provider.deleteSite(spec(REV1, 1, null))).as("idempotent").isTrue();
	}

	@Test
	void aDistributionDeletedOutsideThePlatformIsCreatedAgain() {
		deployed(REV1, 1, null);
		deleted = true;
		config = null;

		SiteState state = provider.ensureSite(new SiteSpec(SITE, TENANT, APP, "web", REV1, 1, null, "E1"));

		assertThat(state.status()).isEqualTo(SiteState.Status.PROGRESSING);
		assertThat(state.message()).isEqualTo("creating the distribution");
	}

	private void deployed(UUID revision, long generation, String apiHost) {
		provider.ensureSite(spec(revision, generation, apiHost));
		status = "Deployed";
		provider.ensureSite(spec(revision, generation, apiHost));
		assertThat(provider.ensureSite(spec(revision, generation, apiHost)).status()).isEqualTo(SiteState.Status.DEPLOYED);
		deleted = false;
	}

	/** What CloudFront does on creation and update: fills in the settings left out. */
	private static DistributionConfig withCloudFrontDefaults(DistributionConfig config) {
		List<Origin> origins = config.origins().items().stream().map(origin -> {
			Origin.Builder builder = origin.toBuilder()
					.connectionAttempts(origin.connectionAttempts() == null ? 3 : origin.connectionAttempts())
					.connectionTimeout(origin.connectionTimeout() == null ? 10 : origin.connectionTimeout());
			if (origin.customOriginConfig() != null) {
				builder.customOriginConfig(origin.customOriginConfig().toBuilder()
						.originReadTimeout(origin.customOriginConfig().originReadTimeout() == null ? 30
								: origin.customOriginConfig().originReadTimeout())
						.originKeepaliveTimeout(origin.customOriginConfig().originKeepaliveTimeout() == null ? 5
								: origin.customOriginConfig().originKeepaliveTimeout())
						.build());
			}
			return builder.build();
		}).toList();
		return config.toBuilder()
				.origins(config.origins().toBuilder().items(origins).build())
				.defaultCacheBehavior(config.defaultCacheBehavior().toBuilder()
						.smoothStreaming(config.defaultCacheBehavior().smoothStreaming() == null ? Boolean.FALSE
								: config.defaultCacheBehavior().smoothStreaming())
						.build())
				.build();
	}

	/** What CloudFront refuses on update: "OriginReadTimeout is required for updates", and the like. */
	private static void rejectMissingDefaults(DistributionConfig config) {
		for (Origin origin : config.origins().items()) {
			if (origin.customOriginConfig() != null && origin.customOriginConfig().originReadTimeout() == null) {
				throw software.amazon.awssdk.services.cloudfront.model.IllegalUpdateException.builder()
						.message("OriginReadTimeout is required for updates.").build();
			}
		}
		if (config.defaultCacheBehavior().smoothStreaming() == null || config.cacheBehaviors().items() != null
				&& config.cacheBehaviors().items().stream().anyMatch(behavior -> behavior.smoothStreaming() == null)) {
			throw software.amazon.awssdk.services.cloudfront.model.InvalidArgumentException.builder()
					.message("The parameter SmoothStreaming flag is missing.").build();
		}
	}

	private Distribution distribution() {
		return Distribution.builder().id("E1").arn("arn:aws:cloudfront::000000000000:distribution/E1")
				.domainName("d1.cloudfront.net").status(status).distributionConfig(config).build();
	}

	private Origin origin(String id) {
		return config.origins().items().stream().filter(origin -> origin.id().equals(id)).findFirst().orElse(null);
	}

	private static SiteSpec spec(UUID revision, long generation, String apiHost) {
		return new SiteSpec(SITE, TENANT, APP, "web", revision, generation, apiHost, null);
	}

	private static SiteFile file(String path, String contentType, String cacheControl) {
		return new SiteFile(path, contentType, cacheControl, path.getBytes(StandardCharsets.UTF_8));
	}
}
