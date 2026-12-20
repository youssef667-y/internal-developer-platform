package com.example.minipaas.service;

import com.example.minipaas.domain.Addon;
import com.example.minipaas.domain.AddonRepository;
import com.example.minipaas.domain.AddonStatus;
import com.example.minipaas.domain.Revision;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * Turns a service's {@code needs} into the add-on edges stored in its revision, and back into
 * names for responses (ADR 0021).
 */
@Component
class AddonNeeds {

	private final AddonRepository addons;

	AddonNeeds(AddonRepository addons) {
		this.addons = addons;
	}

	/**
	 * The edges for {@code needs}, by variable name. Only add-ons of the service's own application
	 * that are not being deleted can be needed.
	 */
	Map<String, UUID> resolve(UUID applicationId, List<AddonNeed> needs) {
		Map<String, UUID> edges = new TreeMap<>();
		if (needs == null || needs.isEmpty()) {
			return edges;
		}
		if (applicationId == null) {
			throw PlatformException.invalid("INVALID_REQUEST",
					"Only a service in an application can need add-ons; create it with an applicationId");
		}
		for (AddonNeed need : needs) {
			if (need == null || need.addon() == null || need.addon().isBlank()) {
				throw PlatformException.invalid("INVALID_REQUEST", "Each need names an add-on");
			}
			Addon addon = addons.findByApplicationIdAndNameAndStatusNot(applicationId, need.addon(), AddonStatus.DELETED)
					.orElseThrow(() -> PlatformException.notFound("ADDON_NOT_FOUND",
							"The application has no add-on named '" + need.addon() + "'"));
			if (addon.isDeletingOrDeleted()) {
				throw PlatformException.conflict("ADDON_DELETING", "Add-on '" + addon.getName() + "' is being deleted");
			}
			String env = need.envName();
			EnvironmentVariables.validateName(env);
			if (edges.put(env, addon.getId()) != null) {
				throw PlatformException.invalid("INVALID_REQUEST",
						"Two add-ons cannot both be injected as " + env + "; give one of them another env name");
			}
		}
		return edges;
	}

	/**
	 * Refuses to deploy (or roll back to) a revision that needs an add-on that is gone or going:
	 * its tasks could not start.
	 */
	void requireLive(Revision revision) {
		if (revision.getAddons().isEmpty()) {
			return;
		}
		Map<UUID, Addon> found = addonsOf(List.of(revision));
		new TreeMap<>(revision.getAddons()).forEach((env, addonId) -> {
			Addon addon = found.get(addonId);
			if (addon == null || addon.isDeletingOrDeleted()) {
				throw PlatformException.conflict("ADDON_DELETED", "Revision " + revision.getNumber() + " needs add-on "
						+ (addon == null ? addonId.toString() : "'" + addon.getName() + "'") + " as " + env
						+ ", which is deleted");
			}
		});
	}

	/** The add-ons by id, for the given revisions' edges. */
	Map<UUID, Addon> addonsOf(Collection<Revision> revisions) {
		List<UUID> ids = revisions.stream().flatMap(revision -> revision.getAddons().values().stream()).distinct().toList();
		return ids.isEmpty() ? Map.of()
				: addons.findByIdIn(ids).stream().collect(Collectors.toMap(Addon::getId, Function.identity()));
	}

	/** The revision's needs as the API shows them. */
	static List<NeedResponse> describe(Revision revision, Map<UUID, Addon> addons) {
		return new TreeMap<>(revision.getAddons()).entrySet().stream()
				.map(edge -> {
					Addon addon = addons.get(edge.getValue());
					return new NeedResponse(addon == null ? null : addon.getName(), edge.getKey(), edge.getValue(),
							addon == null ? AddonStatus.DELETED.name() : addon.getStatus().name());
				})
				.toList();
	}

	/**
	 * Why the revision cannot roll out yet: the first add-on it needs that is not available, or
	 * null when all are.
	 */
	static String waitingFor(Revision revision, Map<UUID, Addon> addons) {
		for (Map.Entry<String, UUID> edge : new TreeMap<>(revision.getAddons()).entrySet()) {
			Addon addon = addons.get(edge.getValue());
			if (addon == null || addon.isDeletingOrDeleted()) {
				return "Add-on needed as " + edge.getKey() + " is deleted";
			}
			if (addon.getStatus() != AddonStatus.AVAILABLE) {
				return "Waiting for add-on " + addon.getName() + " (" + addon.getStatus() + ")";
			}
		}
		return null;
	}

	/**
	 * One add-on a revision needs.
	 *
	 * @param addon  its name, or null if it no longer exists
	 * @param env    the variable its connection string is injected as
	 * @param status the add-on's status
	 */
	public record NeedResponse(String addon, String env, UUID addonId, String status) {
	}
}
