package com.example.minipaas.service;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.util.Map;
import java.util.UUID;

/**
 * A deploy. Either names an existing revision, or changes some fields of the desired revision
 * (fields left null keep their current value), or only changes the replica count.
 */
public record DeployServiceRequest(
		UUID revisionId,
		@Size(max = 255) String image,
		@Min(1) Integer cpu,
		@Min(1) Integer memory,
		@Min(1) @Max(65535) Integer port,
		@Size(max = 255) String healthCheckPath,
		@Min(1) @Max(100) Integer replicas,
		Map<String, String> env) {

	/** Whether the request changes anything that lives in a revision. */
	boolean changesRevision() {
		return image != null || cpu != null || memory != null || port != null || healthCheckPath != null
				|| env != null;
	}
}
