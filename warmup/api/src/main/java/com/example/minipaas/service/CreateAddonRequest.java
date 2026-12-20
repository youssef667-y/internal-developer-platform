package com.example.minipaas.service;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * A managed add-on for an application. Only {@code postgres} on the {@code small} plan exists
 * (ADR 0021); both are the defaults.
 */
public record CreateAddonRequest(
		@NotBlank @Size(max = 40) @Pattern(regexp = "[a-z](-?[a-z0-9])*",
				message = "must start with a letter and contain only a-z, 0-9 and single hyphens, not at the end")
		String name,
		String type,
		String plan) {
}
