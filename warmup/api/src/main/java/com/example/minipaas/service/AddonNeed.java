package com.example.minipaas.service;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * A service's dependency on an add-on of its application (ADR 0021): the add-on's connection
 * string is injected as {@code env}, {@code DATABASE_URL} unless another name is given.
 */
public record AddonNeed(@NotBlank @Size(max = 100) String addon, @Size(max = 128) String env) {

	public static final String DEFAULT_ENV = "DATABASE_URL";

	String envName() {
		return env == null || env.isBlank() ? DEFAULT_ENV : env;
	}
}
