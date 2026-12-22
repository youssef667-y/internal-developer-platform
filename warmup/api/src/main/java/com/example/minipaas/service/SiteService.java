package com.example.minipaas.service;

import com.example.minipaas.domain.Application;
import com.example.minipaas.domain.ApplicationRepository;
import com.example.minipaas.domain.Service;
import com.example.minipaas.domain.ServiceRepository;
import com.example.minipaas.domain.ServiceStatus;
import com.example.minipaas.domain.Site;
import com.example.minipaas.domain.SiteRepository;
import com.example.minipaas.domain.SiteRevision;
import com.example.minipaas.domain.SiteRevisionRepository;
import com.example.minipaas.domain.SiteStatus;
import com.example.minipaas.provider.aws.AwsCalls;
import com.example.minipaas.provider.site.SiteProvider;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

/**
 * Static sites of applications (ADR 0024).
 *
 * <p>An upload is the one write that touches AWS from a request: the build has to be stored
 * somewhere before it can be deployed, and the API has it in hand. It goes through the
 * {@link SiteProvider}, under a prefix nothing serves yet, and outside any transaction, so a slow
 * upload holds no database connection. Only then are the revision and the desired state
 * recorded; the reconciler does the rest, as for everything else. A build is never changed once
 * stored, so a rollback is only a change of desired state.
 */
@org.springframework.stereotype.Service
public class SiteService {

	private static final Logger log = LoggerFactory.getLogger(SiteService.class);

	private final ApplicationRepository applications;
	private final SiteRepository sites;
	private final SiteRevisionRepository revisions;
	private final ServiceRepository services;
	private final SiteProvider siteProvider;
	private final ServiceLookup lookup;
	private final CurrentActor actor;
	private final AuditLog auditLog;
	private final TransactionTemplate transactions;
	private final TransactionTemplate reads;
	private final int maxSitesPerTenant;

	SiteService(
			ApplicationRepository applications,
			SiteRepository sites,
			SiteRevisionRepository revisions,
			ServiceRepository services,
			SiteProvider siteProvider,
			ServiceLookup lookup,
			CurrentActor actor,
			AuditLog auditLog,
			PlatformTransactionManager transactionManager,
			@Value("${platform.sites.max-per-tenant:3}") int maxSitesPerTenant) {
		this.applications = applications;
		this.sites = sites;
		this.revisions = revisions;
		this.services = services;
		this.siteProvider = siteProvider;
		this.lookup = lookup;
		this.actor = actor;
		this.auditLog = auditLog;
		this.transactions = new TransactionTemplate(transactionManager);
		this.reads = new TransactionTemplate(transactionManager);
		this.reads.setReadOnly(true);
		this.maxSitesPerTenant = maxSitesPerTenant;
	}

	/**
	 * Creates a site from its first build.
	 *
	 * @param api the name of the application's web service {@code /api/*} goes to, or null
	 */
	public SiteResponse create(UUID applicationId, String name, String api, MultipartFile archive) {
		if (name == null || name.length() > Site.MAX_NAME_LENGTH || !Site.NAME.matcher(name).matches()) {
			throw PlatformException.invalid("INVALID_REQUEST", "A site name is 1 to " + Site.MAX_NAME_LENGTH
					+ " lowercase letters, digits and single hyphens, starting with a letter");
		}
		String apiName = api == null || api.isBlank() ? null : api.trim();
		UUID tenantId = lookup.tenantId();
		UUID apiServiceId = reads.execute(status -> checkCanCreate(tenantId, applicationId, name, apiName));
		SiteArchive.Contents contents = read(archive);

		UUID siteId = UUID.randomUUID();
		UUID revisionId = UUID.randomUUID();
		siteProvider.uploadRevision(siteId, revisionId, contents.files());
		try {
			return transactions.execute(status -> {
				checkCanCreate(tenantId, applicationId, name, apiName);
				Site site = sites.saveAndFlush(new Site(siteId, tenantId, applicationId, name, apiServiceId));
				revisions.saveAndFlush(new SiteRevision(revisionId, siteId, 1, contents.files().size(),
						contents.totalBytes(), actor.name()));
				site.deploy(revisionId);
				sites.saveAndFlush(site);
				Map<String, Object> details = new LinkedHashMap<>();
				details.put("name", name);
				details.put("revision", 1);
				details.put("files", contents.files().size());
				if (apiName != null) {
					details.put("api", apiName);
				}
				auditLog.recordForSite("site.create", applicationId, siteId, details);
				return toResponse(site);
			});
		} catch (RuntimeException failed) {
			// Nothing refers to the uploaded build: remove it rather than leave it behind.
			discardUpload(siteId);
			throw failed;
		}
	}

	/** Uploads a new build and deploys it. */
	public SiteResponse deploy(UUID siteId, MultipartFile archive) {
		reads.executeWithoutResult(status -> requireDeployable(site(siteId)));
		SiteArchive.Contents contents = read(archive);
		UUID revisionId = UUID.randomUUID();
		siteProvider.uploadRevision(siteId, revisionId, contents.files());
		return transactions.execute(status -> {
			Site site = site(siteId);
			requireDeployable(site);
			int number = revisions.findMaxNumber(siteId) + 1;
			revisions.saveAndFlush(new SiteRevision(revisionId, siteId, number, contents.files().size(),
					contents.totalBytes(), actor.name()));
			site.deploy(revisionId);
			sites.saveAndFlush(site);
			auditLog.recordForSite("site.deploy", site.getApplicationId(), siteId,
					Map.of("name", site.getName(), "revision", number, "files", contents.files().size()));
			return toResponse(site);
		});
	}

	/** Serves an earlier build again: its files are still stored, so nothing is uploaded. */
	public SiteResponse rollback(UUID siteId, int revisionNumber) {
		return transactions.execute(status -> {
			Site site = site(siteId);
			requireDeployable(site);
			SiteRevision target = revisions.findBySiteIdAndNumber(siteId, revisionNumber)
					.orElseThrow(() -> PlatformException.notFound("SITE_REVISION_NOT_FOUND",
							"Site " + site.getName() + " has no revision " + revisionNumber));
			if (target.getId().equals(site.getDesiredRevisionId())) {
				throw PlatformException.conflict("ROLLBACK_NOT_POSSIBLE",
						"Revision " + revisionNumber + " is already the one being served");
			}
			Integer from = number(site.getDesiredRevisionId());
			site.deploy(target.getId());
			sites.saveAndFlush(site);
			Map<String, Object> details = new LinkedHashMap<>();
			details.put("name", site.getName());
			details.put("revision", revisionNumber);
			details.put("from", from);
			auditLog.recordForSite("site.rollback", site.getApplicationId(), siteId, details);
			return toResponse(site);
		});
	}

	public SiteResponse get(UUID siteId) {
		return reads.execute(status -> toResponse(site(siteId)));
	}

	/**
	 * Deletes the site: its distribution, then every build. {@code confirm} must repeat its name.
	 */
	public SiteResponse delete(UUID siteId, String confirm) {
		return transactions.execute(status -> {
			Site site = site(siteId);
			if (site.isDeletingOrDeleted()) {
				return toResponse(site);
			}
			if (!Objects.equals(site.getName(), confirm)) {
				throw PlatformException.invalid("CONFIRMATION_REQUIRED", "Deleting the site needs ?confirm=" + site.getName());
			}
			site.markDeleting();
			sites.saveAndFlush(site);
			auditLog.recordForSite("site.delete", site.getApplicationId(), siteId, Map.of("name", site.getName()));
			return toResponse(site);
		});
	}

	/** The sites of an application, for its component list. */
	List<Site> sitesOf(UUID applicationId) {
		return sites.findByApplicationIdAndStatusNotOrderByCreatedAt(applicationId, SiteStatus.DELETED);
	}

	SiteResponse toResponse(Site site) {
		List<SiteResponse.RevisionSummary> latest = revisions.findTop20BySiteIdOrderByNumberDesc(site.getId()).stream()
				.map(revision -> SiteResponse.RevisionSummary.from(revision, site))
				.toList();
		String api = site.getApiServiceId() == null ? null
				: services.findById(site.getApiServiceId()).map(Service::getName).orElse(null);
		return new SiteResponse(site.getId(), site.getApplicationId(), site.getName(), site.getStatus().name(),
				site.isLive(), url(site), api, number(site.getLiveRevisionId()), number(site.getDesiredRevisionId()),
				message(site), latest, site.getCreatedAt(), site.getUpdatedAt());
	}

	static String url(Site site) {
		return site.getDomainName() == null ? null : "https://" + site.getDomainName();
	}

	static String message(Site site) {
		if (site.getLastError() != null) {
			return AwsCalls.maskAccountIds(site.getLastError());
		}
		return switch (site.getStatus()) {
			case CREATING -> "Creating the CloudFront distribution (about 5 minutes)";
			case DEPLOYING -> "Switching to the new build and clearing the cache";
			case DELETING -> "Disabling and deleting the distribution, then the files";
			default -> null;
		};
	}

	private UUID checkCanCreate(UUID tenantId, UUID applicationId, String name, String apiName) {
		Application application = applications.findByIdAndTenantId(applicationId, tenantId)
				.orElseThrow(() -> PlatformException.notFound("APPLICATION_NOT_FOUND",
						"Application " + applicationId + " was not found"));
		if (application.isDeletingOrDeleted()) {
			throw PlatformException.conflict("APPLICATION_DELETING", "The application is being deleted");
		}
		if (sites.findByApplicationIdAndNameAndStatusNot(applicationId, name, SiteStatus.DELETED).isPresent()) {
			throw PlatformException.conflict("SITE_NAME_EXISTS", "The application already has a site named '" + name + "'");
		}
		if (sites.countByTenantIdAndStatusNot(tenantId, SiteStatus.DELETED) >= maxSitesPerTenant) {
			throw PlatformException.conflict("QUOTA_EXCEEDED", "A team can have at most " + maxSitesPerTenant
					+ " static sites, each with a CloudFront distribution of its own. Delete one first.");
		}
		if (apiName == null) {
			return null;
		}
		return services.findByApplicationIdAndStatusNotOrderByCreatedAt(applicationId, ServiceStatus.DELETED).stream()
				.filter(service -> service.getName().equals(apiName) && !service.isDeletingOrDeleted())
				.map(Service::getId)
				.findFirst()
				.orElseThrow(() -> PlatformException.invalid("API_SERVICE_NOT_FOUND",
						"The application has no web service named '" + apiName + "' for /api/*"));
	}

	private Site site(UUID siteId) {
		return sites.findByIdAndTenantId(siteId, lookup.tenantId())
				.orElseThrow(() -> PlatformException.notFound("SITE_NOT_FOUND", "Site " + siteId + " was not found"));
	}

	private static void requireDeployable(Site site) {
		if (site.isDeletingOrDeleted()) {
			throw PlatformException.conflict("SITE_DELETING", "Site " + site.getName() + " is being deleted");
		}
	}

	private Integer number(UUID revisionId) {
		return revisionId == null ? null : revisions.findById(revisionId).map(SiteRevision::getNumber).orElse(null);
	}

	private static SiteArchive.Contents read(MultipartFile archive) {
		if (archive == null || archive.isEmpty()) {
			throw PlatformException.invalid("INVALID_ARCHIVE", "Upload the build as a zip file in the part 'archive'");
		}
		try (InputStream input = archive.getInputStream()) {
			return SiteArchive.read(input);
		} catch (IOException unreadable) {
			throw PlatformException.invalid("INVALID_ARCHIVE", "The upload could not be read");
		}
	}

	private void discardUpload(UUID siteId) {
		try {
			siteProvider.deleteSite(new com.example.minipaas.provider.site.SiteSpec(siteId, null, null, null, null, 0,
					null, null));
		} catch (RuntimeException cleanupFailed) {
			log.warn("Could not remove the upload of a site that was not created ({}): {}", siteId,
					cleanupFailed.getMessage());
		}
	}
}
