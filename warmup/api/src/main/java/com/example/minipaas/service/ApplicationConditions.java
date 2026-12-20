package com.example.minipaas.service;

import com.example.minipaas.domain.Application;
import com.example.minipaas.domain.ApplicationStatus;
import java.util.List;
import java.util.stream.Collectors;

/**
 * An application's conditions, derived from its components on every read (ADR 0021): it is
 * {@code Ready} only when every component is, and {@code Degraded} names the failing ones.
 */
final class ApplicationConditions {

	static final String READY = "Ready";
	static final String PROGRESSING = "Progressing";
	static final String DEGRADED = "Degraded";
	private static final String FAILING = "DEGRADED";

	private ApplicationConditions() {
	}

	static ApplicationResponse response(Application application, List<ApplicationResponse.ComponentResponse> components,
			List<ApplicationResponse.FinalSnapshotResponse> finalSnapshots) {
		List<ApplicationResponse.ComponentResponse> failing = components.stream()
				.filter(component -> FAILING.equals(component.status()))
				.toList();
		List<ApplicationResponse.ComponentResponse> moving = components.stream()
				.filter(component -> !component.ready() && !FAILING.equals(component.status()))
				.toList();
		boolean allReady = !components.isEmpty() && failing.isEmpty() && moving.isEmpty();

		String state;
		List<ConditionResponse> conditions;
		if (application.getStatus() == ApplicationStatus.DELETED) {
			state = "DELETED";
			conditions = List.of(
					ConditionResponse.of(READY, false, "Deleted", "The application was deleted"),
					ConditionResponse.of(PROGRESSING, false, "Deleted", null),
					ConditionResponse.of(DEGRADED, false, "Deleted", null));
		} else if (application.getStatus() == ApplicationStatus.DELETING) {
			state = "DELETING";
			conditions = List.of(
					ConditionResponse.of(READY, false, "Deleting", "The application is being deleted"),
					ConditionResponse.of(PROGRESSING, true, "Deleting", components.isEmpty() ? null
							: "Deleting " + names(components) + ": services first, then add-ons with a final snapshot"),
					degraded(failing));
		} else if (components.isEmpty()) {
			state = "EMPTY";
			conditions = List.of(
					ConditionResponse.of(READY, false, "NoComponents", "Add a service or an add-on"),
					ConditionResponse.of(PROGRESSING, false, "NoComponents", null),
					ConditionResponse.of(DEGRADED, false, "AsExpected", null));
		} else {
			state = allReady ? "READY" : !failing.isEmpty() ? "DEGRADED" : "PROGRESSING";
			conditions = List.of(
					allReady
							? ConditionResponse.of(READY, true, "AllComponentsReady", null)
							: ConditionResponse.of(READY, false, "ComponentsNotReady",
									"Not ready: " + names(failing.isEmpty() ? moving : failing)),
					moving.isEmpty()
							? ConditionResponse.of(PROGRESSING, false, "Settled", null)
							: ConditionResponse.of(PROGRESSING, true, "ComponentsProgressing", describe(moving)),
					degraded(failing));
		}
		return new ApplicationResponse(application.getId(), application.getName(), application.getStatus().name(),
				state, conditions, components, finalSnapshots, application.getCreatedAt(), application.getUpdatedAt());
	}

	private static ConditionResponse degraded(List<ApplicationResponse.ComponentResponse> failing) {
		return failing.isEmpty()
				? ConditionResponse.of(DEGRADED, false, "AsExpected", null)
				: ConditionResponse.of(DEGRADED, true, "ComponentsFailing", describe(failing));
	}

	private static String names(List<ApplicationResponse.ComponentResponse> components) {
		return components.stream().map(ApplicationResponse.ComponentResponse::name).collect(Collectors.joining(", "));
	}

	private static String describe(List<ApplicationResponse.ComponentResponse> components) {
		return components.stream()
				.map(component -> component.name() + " (" + (component.message() == null
						? component.status() : component.message()) + ")")
				.collect(Collectors.joining("; "));
	}
}
