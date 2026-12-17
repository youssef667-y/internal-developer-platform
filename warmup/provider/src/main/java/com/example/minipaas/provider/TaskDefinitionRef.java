package com.example.minipaas.provider;

import java.util.UUID;

public record TaskDefinitionRef(String family, String revision, UUID serviceId) {
	public TaskDefinitionRef {
		if (family == null || family.isBlank() || revision == null || revision.isBlank() || serviceId == null) {
			throw new IllegalArgumentException("family, revision, and serviceId are required");
		}
	}
}
