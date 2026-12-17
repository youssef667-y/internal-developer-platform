package com.example.minipaas.service;

import java.util.UUID;

/**
 * The tenant on whose behalf the current request runs. Every read and write of the API is scoped
 * to it through {@link ServiceLookup}.
 */
public interface CurrentTenant {

	UUID id();
}
