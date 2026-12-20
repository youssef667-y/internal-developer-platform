package com.example.minipaas.domain;

public enum ApplicationStatus {
	ACTIVE,
	/** Its components are being torn down, services first, add-ons last. */
	DELETING,
	DELETED
}
