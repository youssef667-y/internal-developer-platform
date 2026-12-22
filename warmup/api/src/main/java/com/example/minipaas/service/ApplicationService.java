package com.example.minipaas.service;

import com.example.minipaas.domain.Addon;
import com.example.minipaas.domain.AddonRepository;
import com.example.minipaas.domain.AddonStatus;
import com.example.minipaas.domain.Application;
import com.example.minipaas.domain.ApplicationRepository;
import com.example.minipaas.domain.ApplicationStatus;
import com.example.minipaas.domain.Revision;
import com.example.minipaas.domain.RevisionRepository;
import com.example.minipaas.domain.Service;
import com.example.minipaas.domain.ServiceRepository;
import com.example.minipaas.domain.ServiceStatus;
import com.example.minipaas.domain.Site;
import com.example.minipaas.domain.SiteRepository;
import com.example.minipaas.domain.SiteStatus;
import com.example.minipaas.provider.aws.AwsCalls;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applications and their add-ons (ADR 0021). Like every other write, these only record desired
 * state; the reconcilers create and delete the AWS resources.
 */
@org.springframework.stereotype.Service
public class ApplicationService {

	static final String WEB_SERVICE = "web-service";
	static final String STATIC_SITE = "static-site";

	private final ApplicationRepository applications;
	private final AddonRepository addons;
	private final SiteRepository sites;
	private final ServiceRepository services;
	private final RevisionRepository revisions;
	private final AddonNeeds needs;
	private final ServiceLookup lookup;
	private final AuditLog auditLog;
	private final int maxAddonsPerTenant;
	private final Clock clock = Clock.systemUTC();

	ApplicationService(
			ApplicationRepository applications,
			AddonRepository addons,
			SiteRepository sites,
			ServiceRepository services,
			RevisionRepository revisions,
			AddonNeeds needs,
			ServiceLookup lookup,
			AuditLog auditLog,
			@Value("${platform.addons.max-per-tenant:2}") int maxAddonsPerTenant) {
		this.applications = applications;
		this.addons = addons;
		this.sites = sites;
		this.services = services;
		this.revisions = revisions;
		this.needs = needs;
		this.lookup = lookup;
		this.auditLog = auditLog;
		this.maxAddonsPerTenant = maxAddonsPerTenant;
	}

	@Transactional
	public ApplicationResponse create(CreateApplicationRequest request) {
		UUID tenantId = lookup.tenantId();
		if (applications.existsByTenantIdAndNameAndStatusNot(tenantId, request.name(), ApplicationStatus.DELETED)) {
			throw PlatformException.conflict("APPLICATION_NAME_EXISTS",
					"An application named '" + request.name() + "' already exists");
		}
		Application application = applications.saveAndFlush(new Application(tenantId, request.name()));
		auditLog.recordForApplication("application.create", application.getId(), null,
				Map.of("name", application.getName()));
		return toResponse(application);
	}

	@Transactional(readOnly = true)
	public Page<ApplicationResponse> list(Pageable pageable) {
		return applications.findByTenantIdAndStatusNot(lookup.tenantId(), ApplicationStatus.DELETED, pageable)
				.map(this::toResponse);
	}

	@Transactional(readOnly = true)
	public ApplicationResponse get(UUID applicationId) {
		return toResponse(application(applicationId));
	}

	/**
	 * Deletes the application and everything in it, in reverse order: the sites and services now,
	 * each add-on once no live service needs it, with a final snapshot. {@code confirm} must repeat
	 * the application's name.
	 */
	@Transactional
	public ApplicationResponse delete(UUID applicationId, String confirm) {
		Application application = application(applicationId);
		if (application.isDeletingOrDeleted()) {
			return toResponse(application);
		}
		requireConfirmation(application.getName(), confirm, "application");
		Instant now = clock.instant();
		application.markDeleting();
		applications.save(application);
		for (Site site : sites.findByApplicationIdAndStatusNotOrderByCreatedAt(applicationId, SiteStatus.DELETED)) {
			if (!site.isDeletingOrDeleted()) {
				site.markDeleting();
				sites.save(site);
				auditLog.recordForSite("site.delete", applicationId, site.getId(),
						Map.of("name", site.getName(), "application", application.getName()));
			}
		}
		for (Service service : services.findByApplicationIdAndStatusNotOrderByCreatedAt(applicationId, ServiceStatus.DELETED)) {
			if (!service.isDeletingOrDeleted()) {
				service.markDeleting();
				services.save(service);
				auditLog.record("service.delete", service.getId(),
						Map.of("name", service.getName(), "application", application.getName()));
			}
		}
		for (Addon addon : addons.findByApplicationIdAndStatusNotOrderByCreatedAt(applicationId, AddonStatus.DELETED)) {
			markDeleting(addon, now);
		}
		auditLog.recordForApplication("application.delete", applicationId, null, Map.of("name", application.getName()));
		return toResponse(application);
	}

	@Transactional
	public AddonResponse createAddon(UUID applicationId, CreateAddonRequest request) {
		Application application = application(applicationId);
		if (application.isDeletingOrDeleted()) {
			throw PlatformException.conflict("APPLICATION_DELETING", "The application is being deleted");
		}
		String type = request.type() == null || request.type().isBlank() ? Addon.TYPE_POSTGRES : request.type();
		if (!Addon.TYPE_POSTGRES.equals(type)) {
			throw PlatformException.invalid("INVALID_REQUEST", "Unknown add-on type '" + type + "'; only postgres exists");
		}
		String plan = request.plan() == null || request.plan().isBlank() ? Addon.PLAN_SMALL : request.plan();
		if (!Addon.PLAN_SMALL.equals(plan)) {
			throw PlatformException.invalid("INVALID_REQUEST", "Unknown plan '" + plan + "'; only small exists");
		}
		UUID tenantId = application.getTenantId();
		if (addons.findByApplicationIdAndNameAndStatusNot(applicationId, request.name(), AddonStatus.DELETED).isPresent()) {
			throw PlatformException.conflict("ADDON_NAME_EXISTS",
					"The application already has an add-on named '" + request.name() + "'");
		}
		if (addons.countByTenantIdAndStatusNot(tenantId, AddonStatus.DELETED) >= maxAddonsPerTenant) {
			throw PlatformException.conflict("QUOTA_EXCEEDED", "A team can have at most " + maxAddonsPerTenant
					+ " add-ons; each database costs about $15 a month. Delete one first.");
		}
		Addon addon = addons.saveAndFlush(new Addon(tenantId, applicationId, request.name(), type, plan));
		auditLog.recordForApplication("addon.create", applicationId, addon.getId(),
				Map.of("name", addon.getName(), "type", type, "plan", plan));
		return AddonResponse.from(addon, List.of());
	}

	@Transactional(readOnly = true)
	public AddonResponse addon(UUID addonId) {
		Addon addon = addonOfTenant(addonId);
		return AddonResponse.from(addon, dependentNames(addon));
	}

	/**
	 * Deletes one add-on, with a final snapshot, if no live service needs it. {@code confirm} must
	 * repeat the add-on's name.
	 */
	@Transactional
	public AddonResponse deleteAddon(UUID addonId, String confirm) {
		Addon addon = addonOfTenant(addonId);
		if (addon.isDeletingOrDeleted()) {
			return AddonResponse.from(addon, dependentNames(addon));
		}
		requireConfirmation(addon.getName(), confirm, "add-on");
		List<String> dependents = dependentNames(addon);
		if (!dependents.isEmpty()) {
			throw PlatformException.conflict("ADDON_IN_USE", "Add-on '" + addon.getName() + "' is needed by "
					+ String.join(", ", dependents) + ": deploy them without it, or delete them first");
		}
		markDeleting(addon, clock.instant());
		return AddonResponse.from(addon, List.of());
	}

	private void markDeleting(Addon addon, Instant now) {
		if (addon.isDeletingOrDeleted()) {
			return;
		}
		addon.markDeleting(addon.finalSnapshotNameAt(now));
		addons.save(addon);
		auditLog.recordForApplication("addon.delete", addon.getApplicationId(), addon.getId(),
				Map.of("name", addon.getName(), "finalSnapshot", addon.getFinalSnapshotName()));
	}

	private Application application(UUID applicationId) {
		return applications.findByIdAndTenantId(applicationId, lookup.tenantId())
				.orElseThrow(() -> PlatformException.notFound("APPLICATION_NOT_FOUND",
						"Application " + applicationId + " was not found"));
	}

	private Addon addonOfTenant(UUID addonId) {
		return addons.findByIdAndTenantId(addonId, lookup.tenantId())
				.orElseThrow(() -> PlatformException.notFound("ADDON_NOT_FOUND", "Add-on " + addonId + " was not found"));
	}

	private List<String> dependentNames(Addon addon) {
		List<UUID> ids = addons.findLiveDependentServiceIds(addon.getId());
		return services.findAllById(ids).stream().map(Service::getName).sorted().toList();
	}

	private static void requireConfirmation(String name, String confirm, String what) {
		if (!Objects.equals(name, confirm)) {
			throw PlatformException.invalid("CONFIRMATION_REQUIRED", "Deleting the " + what + " needs ?confirm=" + name
					+ ". Databases are deleted with a final snapshot.");
		}
	}

	private ApplicationResponse toResponse(Application application) {
		List<Service> appServices = services.findByApplicationIdAndStatusNotOrderByCreatedAt(
				application.getId(), ServiceStatus.DELETED);
		List<Addon> appAddons = addons.findByApplicationIdAndStatusNotOrderByCreatedAt(
				application.getId(), AddonStatus.DELETED);
		Map<UUID, Revision> desired = revisions.findAllById(appServices.stream()
						.map(Service::getDesiredRevisionId).filter(Objects::nonNull).toList()).stream()
				.collect(Collectors.toMap(Revision::getId, Function.identity()));
		Map<UUID, Addon> needed = needs.addonsOf(desired.values());

		List<ApplicationResponse.ComponentResponse> components = new ArrayList<>();
		for (Service service : appServices) {
			Revision revision = desired.get(service.getDesiredRevisionId());
			components.add(serviceComponent(service, revision, needed));
		}
		for (Addon addon : appAddons) {
			components.add(new ApplicationResponse.ComponentResponse("addon", addon.getId(), addon.getName(),
					addon.getType(), addon.getStatus().name(), addon.getStatus() == AddonStatus.AVAILABLE,
					AwsCalls.maskAccountIds(addon.getLastError()), null, List.of(), null));
		}
		Map<UUID, String> serviceNames = appServices.stream().collect(Collectors.toMap(Service::getId, Service::getName));
		for (Site site : sites.findByApplicationIdAndStatusNotOrderByCreatedAt(application.getId(), SiteStatus.DELETED)) {
			components.add(new ApplicationResponse.ComponentResponse("site", site.getId(), site.getName(), STATIC_SITE,
					site.getStatus().name(), site.isLive(), SiteService.message(site), SiteService.url(site), List.of(),
					site.getApiServiceId() == null ? null : serviceNames.get(site.getApiServiceId())));
		}
		List<ApplicationResponse.FinalSnapshotResponse> finalSnapshots = addons
				.findByApplicationIdAndFinalSnapshotNameNotNullOrderByCreatedAt(application.getId()).stream()
				.map(addon -> new ApplicationResponse.FinalSnapshotResponse(addon.getName(), addon.getFinalSnapshotName(),
						addon.getStatus() == AddonStatus.DELETED))
				.toList();
		return ApplicationConditions.response(application, components, finalSnapshots);
	}

	private static ApplicationResponse.ComponentResponse serviceComponent(
			Service service, Revision revision, Map<UUID, Addon> needed) {
		boolean ready = service.getStatus() == ServiceStatus.RUNNING
				&& service.getObservedGeneration() >= service.getGeneration();
		String message = service.getLastError();
		// A service being deleted is not waiting for anything, even when its add-ons go with it.
		if (message == null && !ready && revision != null && service.getStatus() != ServiceStatus.DELETING) {
			message = AddonNeeds.waitingFor(revision, needed);
		}
		return new ApplicationResponse.ComponentResponse("service", service.getId(), service.getName(), WEB_SERVICE,
				service.getStatus().name(), ready, message, service.getUrl(),
				revision == null ? List.of() : AddonNeeds.describe(revision, needed), null);
	}
}
