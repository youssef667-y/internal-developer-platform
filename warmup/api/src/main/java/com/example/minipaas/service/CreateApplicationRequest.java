package com.example.minipaas.service;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CreateApplicationRequest(
		@NotBlank @Size(max = 54) @Pattern(regexp = "[a-z]([a-z0-9-]*[a-z0-9])?",
				message = "must start with a letter, end with a letter or digit, and contain only a-z, 0-9 and -")
		String name) {
}
