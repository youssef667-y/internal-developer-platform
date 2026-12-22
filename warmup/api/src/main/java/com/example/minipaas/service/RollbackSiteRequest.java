package com.example.minipaas.service;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/** Serve an earlier build of a static site again. */
public record RollbackSiteRequest(@NotNull @Min(1) Integer revision) {
}
