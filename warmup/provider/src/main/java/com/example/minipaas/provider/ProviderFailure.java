package com.example.minipaas.provider;

/**
 * A provider operation failed. The reconciler records the message on the deployment and
 * retries the service with backoff.
 */
public class ProviderFailure extends RuntimeException {

	private final ProviderOperation operation;

	/**
	 * A failure injected by {@link FakeComputeProvider}.
	 */
	public ProviderFailure(ProviderOperation operation) {
		super("Injected provider failure for operation: " + operation);
		this.operation = operation;
	}

	public ProviderFailure(ProviderOperation operation, String detail) {
		this(operation, detail, null);
	}

	public ProviderFailure(ProviderOperation operation, String detail, Throwable cause) {
		super(operation + " failed: " + detail, cause);
		this.operation = operation;
	}

	public ProviderOperation operation() {
		return operation;
	}
}
