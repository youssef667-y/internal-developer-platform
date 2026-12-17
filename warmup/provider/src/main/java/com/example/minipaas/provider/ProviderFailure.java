package com.example.minipaas.provider;

public class ProviderFailure extends RuntimeException {
	public ProviderFailure(ProviderOperation operation) {
		super("Injected provider failure for operation: " + operation);
	}
}
