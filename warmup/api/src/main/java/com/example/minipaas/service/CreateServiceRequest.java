package com.example.minipaas.service;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Map;

public record CreateServiceRequest(
		@NotBlank @Size(max = 100) @Pattern(regexp = "[a-z0-9-]+") String name,
		@NotBlank String image,
		@NotNull @Min(1) Integer cpu,
		@NotNull @Min(1) Integer memory,
		@NotNull @Min(1) @Max(65535) Integer port,
		@NotBlank @Size(max = 255) String healthCheckPath,
		@NotNull @Min(1) @Max(100) Integer replicas,
		Map<String, String> env) {
}
