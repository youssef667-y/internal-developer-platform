package com.example.minipaas.service;

public class DuplicateServiceException extends RuntimeException {
	public DuplicateServiceException(String name) {
		super("A service named '" + name + "' already exists");
	}
}
