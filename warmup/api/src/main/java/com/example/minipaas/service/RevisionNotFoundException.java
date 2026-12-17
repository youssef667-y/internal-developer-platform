package com.example.minipaas.service;

import java.util.UUID;

public class RevisionNotFoundException extends RuntimeException {
	public RevisionNotFoundException(UUID id) {
		super("Revision not found: " + id);
	}
}
