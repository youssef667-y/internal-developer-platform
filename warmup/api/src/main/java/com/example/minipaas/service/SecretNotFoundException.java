package com.example.minipaas.service;

public class SecretNotFoundException extends RuntimeException {
	public SecretNotFoundException(String name) {
		super("Secret not found: " + name);
	}
}
