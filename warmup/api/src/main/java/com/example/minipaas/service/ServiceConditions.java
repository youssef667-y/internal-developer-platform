package com.example.minipaas.service;

import com.example.minipaas.domain.Deployment;
import com.example.minipaas.domain.DeploymentStatus;
import com.example.minipaas.domain.Service;
import com.example.minipaas.domain.ServiceStatus;
import java.util.List;

/**
 * Derives a service's conditions from what the reconciler recorded: its status, last error and
 * running task count, and its latest deployment. Nothing here calls AWS.
 *
 * <ul>
 *   <li><b>Progressing</b>: a rollout or teardown is under way.</li>
 *   <li><b>Available</b>: tasks were running when the service was last observed. Stays true
 *       after a failed deployment while the previous revision keeps serving; false from the
 *       moment a delete is requested, since the teardown stops the tasks.</li>
 *   <li><b>Degraded</b>: the latest deployment failed, or the reconciler keeps hitting errors.</li>
 * </ul>
 */
final class ServiceConditions {

	static final String PROGRESSING = "Progressing";
	static final String AVAILABLE = "Available";
	static final String DEGRADED = "Degraded";

	private ServiceConditions() {
	}

	/**
	 * @param latest         the service's most recent deployment, or null
	 * @param latestRevision the revision number of {@code latest}, or null
	 */
	static List<ConditionResponse> of(Service service, Deployment latest, Integer latestRevision) {
		return of(service, latest, latestRevision, null);
	}

	/**
	 * @param waitingFor why a pending deployment cannot start yet, such as an add-on still being
	 *                   created (ADR 0021), or null
	 */
	static List<ConditionResponse> of(Service service, Deployment latest, Integer latestRevision, String waitingFor) {
		return List.of(progressing(service, latest, latestRevision, waitingFor), available(service),
				degraded(service, latest));
	}

	private static ConditionResponse progressing(Service service, Deployment latest, Integer revision,
			String waitingFor) {
		String revisionLabel = revision == null ? "the desired revision" : "revision " + revision;
		if (service.getStatus() == ServiceStatus.DELETED) {
			return ConditionResponse.of(PROGRESSING, false, "Deleted", "The service was deleted");
		}
		if (service.getStatus() == ServiceStatus.DELETING) {
			return ConditionResponse.of(PROGRESSING, true, "Deleting", "Tearing down the service's AWS resources");
		}
		if (latest == null) {
			boolean behind = service.getObservedGeneration() < service.getGeneration();
			return ConditionResponse.of(PROGRESSING, behind, behind ? "Reconciling" : "Reconciled", null);
		}
		return switch (latest.getStatus()) {
			case PENDING -> waitingFor != null
					? ConditionResponse.of(PROGRESSING, true, "WaitingForAddons", waitingFor)
					: ConditionResponse.of(PROGRESSING, true, "DeploymentPending", "Waiting to roll out " + revisionLabel);
			case IN_PROGRESS -> ConditionResponse.of(PROGRESSING, true, "DeploymentInProgress",
					"Rolling out " + revisionLabel);
			case SUCCEEDED -> service.getStatus() == ServiceStatus.DEPLOYING
					? ConditionResponse.of(PROGRESSING, true, "Restoring", "Restoring " + revisionLabel)
					: ConditionResponse.of(PROGRESSING, false, "DeploymentSucceeded", "Rolled out " + revisionLabel);
			case FAILED, ROLLED_BACK -> ConditionResponse.of(PROGRESSING, false, "DeploymentFailed", latest.getError());
		};
	}

	private static ConditionResponse available(Service service) {
		if (service.getStatus() == ServiceStatus.DELETED) {
			return ConditionResponse.of(AVAILABLE, false, "Deleted", "The service was deleted");
		}
		if (service.getStatus() == ServiceStatus.DELETING) {
			return ConditionResponse.of(AVAILABLE, false, "Deleting", "The service's tasks are being stopped");
		}
		Integer running = service.getRunningReplicas();
		if (running == null) {
			return ConditionResponse.of(AVAILABLE, null, "NotObserved", "The service has not been observed yet");
		}
		String message = running + " of " + service.getReplicas() + " tasks running";
		return running > 0
				? ConditionResponse.of(AVAILABLE, true, "TasksRunning", message)
				: ConditionResponse.of(AVAILABLE, false, "NoTasksRunning", message);
	}

	private static ConditionResponse degraded(Service service, Deployment latest) {
		if (service.getStatus() == ServiceStatus.DEGRADED) {
			boolean deploymentFailed = latest != null && !latest.isActive()
					&& latest.getStatus() != DeploymentStatus.SUCCEEDED;
			return ConditionResponse.of(DEGRADED, true,
					deploymentFailed ? "DeploymentFailed" : "ReconcileError", service.getLastError());
		}
		if (service.getStatus() == ServiceStatus.DELETING && service.getLastError() != null) {
			return ConditionResponse.of(DEGRADED, true, "TeardownError", service.getLastError());
		}
		return ConditionResponse.of(DEGRADED, false, "AsExpected", null);
	}
}
