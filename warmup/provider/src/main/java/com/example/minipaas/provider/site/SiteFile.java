package com.example.minipaas.provider.site;

import java.util.Objects;

/**
 * One file of a static site's build, ready to upload.
 *
 * @param path         relative to the site root, with forward slashes and no leading slash
 * @param contentType  the Content-Type it is served with
 * @param cacheControl the Cache-Control it is served with
 */
public record SiteFile(String path, String contentType, String cacheControl, byte[] content) {

	public SiteFile {
		Objects.requireNonNull(path);
		Objects.requireNonNull(contentType);
		Objects.requireNonNull(cacheControl);
		Objects.requireNonNull(content);
		if (path.isBlank() || path.startsWith("/") || path.contains("\\")) {
			throw new IllegalArgumentException("invalid site file path: " + path);
		}
	}
}
