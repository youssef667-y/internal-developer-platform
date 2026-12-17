package com.example.minipaas.service;

import java.util.Map;
import java.util.UUID;

/**
 * The plain environment variables of the service's desired revision.
 */
public record EnvResponse(UUID serviceId, int revisionNumber, Map<String, String> env) {
}
