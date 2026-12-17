package com.example.minipaas.service;

/**
 * A rollback was requested but there is nothing to go back to: no earlier revision ever deployed
 * successfully, or the requested revision is already the one being deployed or running.
 */
public class RollbackNotPossibleException extends RuntimeException {
	public RollbackNotPossibleException(String message) {
		super(message);
	}
}
