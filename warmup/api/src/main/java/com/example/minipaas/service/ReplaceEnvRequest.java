package com.example.minipaas.service;

import jakarta.validation.constraints.NotNull;
import java.util.Map;

/**
 * The complete new set of plain environment variables; variables left out are removed.
 */
public record ReplaceEnvRequest(@NotNull Map<String, String> env) {
}
