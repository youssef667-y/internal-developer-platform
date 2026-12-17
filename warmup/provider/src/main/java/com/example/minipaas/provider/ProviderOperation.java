package com.example.minipaas.provider;

public enum ProviderOperation {
	ENSURE_TASK_DEFINITION,
	ENSURE_ROUTING,
	ENSURE_SERVICE,
	OBSERVE,
	DELETE_SERVICE,
	PUT_SECRET,
	DELETE_SECRETS,
	READ_LOGS
}
