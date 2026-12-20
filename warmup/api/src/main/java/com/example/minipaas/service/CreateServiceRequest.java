package com.example.minipaas.service;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The name becomes part of a host name ({@code {name}-{tenantShort}.{baseDomain}}), so it must be
 * a DNS label: lowercase letters, digits and hyphens, starting with a letter, at most 54
 * characters so that the label with the tenant suffix stays within 63.
 */
public record CreateServiceRequest(
		@NotBlank @Size(max = 54) @Pattern(regexp = "[a-z]([a-z0-9-]*[a-z0-9])?",
				message = "must start with a letter, end with a letter or digit, and contain only a-z, 0-9 and -")
		String name,
		@NotBlank String image,
		@NotNull @Min(1) Integer cpu,
		@NotNull @Min(1) Integer memory,
		@NotNull @Min(1) @Max(65535) Integer port,
		@NotBlank @Size(max = 255) String healthCheckPath,
		@NotNull @Min(1) @Max(100) Integer replicas,
		Map<String, String> env,
		UUID applicationId,
		@Valid List<AddonNeed> needs) {

	public CreateServiceRequest(String name, String image, Integer cpu, Integer memory, Integer port,
			String healthCheckPath, Integer replicas, Map<String, String> env) {
		this(name, image, cpu, memory, port, healthCheckPath, replicas, env, null, null);
	}
}
