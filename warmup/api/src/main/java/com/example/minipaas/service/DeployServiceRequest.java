package com.example.minipaas.service;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.util.Map;
import java.util.UUID;

public record DeployServiceRequest(
		UUID revisionId,
		@Size(max = 100) String image,
		@Min(1) Integer cpu,
		@Min(1) Integer memory,
		@Min(1) @Max(65535) Integer port,
		@Size(max = 255) String healthCheckPath,
		@Min(1) @Max(100) Integer replicas,
		Map<String, String> env) {
}
