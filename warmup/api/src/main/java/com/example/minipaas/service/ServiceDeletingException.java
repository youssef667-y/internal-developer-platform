package com.example.minipaas.service;

import java.util.UUID;

public class ServiceDeletingException extends RuntimeException {
	public ServiceDeletingException(UUID id) {
		super("Service is being deleted: " + id);
	}
}
