package com.example.minipaas.service;

import jakarta.validation.constraints.NotNull;

/**
 * A secret value. It is passed to the secret store and never stored, logged or returned.
 */
public record PutSecretRequest(@NotNull String value) {

	@Override
	public String toString() {
		return "PutSecretRequest[value=<redacted>]";
	}
}
