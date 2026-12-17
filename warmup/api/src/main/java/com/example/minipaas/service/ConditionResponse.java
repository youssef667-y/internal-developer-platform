package com.example.minipaas.service;

/**
 * One status condition, in the Kubernetes style: {@code status} is {@code True}, {@code False}
 * or {@code Unknown}, {@code reason} a stable CamelCase code, {@code message} for humans.
 */
public record ConditionResponse(String type, String status, String reason, String message) {

	static ConditionResponse of(String type, Boolean status, String reason, String message) {
		String value = status == null ? "Unknown" : status ? "True" : "False";
		return new ConditionResponse(type, value, reason, message);
	}
}
