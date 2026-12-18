package com.example.minipaas.service;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Which container images tenants may run (spec section 12): the platform's own ECR repository and
 * a short list of trusted registries. Checked when an image enters the platform, that is when a
 * service is created or deployed with a new image; a rollback redeploys an image that was checked
 * when it first came in.
 *
 * <p>Entries are compared with the image's full reference, as Docker reads it: {@code nginx:1.28}
 * is {@code docker.io/library/nginx:1.28}. An entry ending in {@code /} allows everything below
 * it; any other entry is a repository and allows its tags and digests only, so
 * {@code …/tenant-services} does not allow {@code …/tenant-services-other}.
 */
@Component
public class ImagePolicy {

	/** Docker's reference grammar: registry host, path components, optional tag and digest. */
	private static final String DOMAIN_COMPONENT = "[a-zA-Z0-9]([a-zA-Z0-9-]*[a-zA-Z0-9])?";
	private static final String PATH_COMPONENT = "[a-z0-9]+((\\.|_|__|-+)[a-z0-9]+)*";
	private static final Pattern REFERENCE = Pattern.compile(
			DOMAIN_COMPONENT + "(\\." + DOMAIN_COMPONENT + ")*(:[0-9]+)?"
					+ "(/" + PATH_COMPONENT + ")+"
					+ "(:[A-Za-z0-9_][A-Za-z0-9_.-]{0,127})?"
					+ "(@sha256:[a-f0-9]{64})?");

	private static final int MAX_LENGTH = 255;

	private final List<String> allowed;

	public ImagePolicy(@Value("${platform.images.allowed:docker.io/library/,public.ecr.aws/}") List<String> allowed) {
		this.allowed = allowed.stream()
				.map(String::trim)
				.filter(entry -> !entry.isEmpty())
				.map(entry -> entry.toLowerCase(Locale.ROOT))
				.toList();
	}

	public void check(String image) {
		String reference = normalize(image);
		if (reference.length() > MAX_LENGTH || !REFERENCE.matcher(reference).matches()) {
			throw new ImageNotAllowedException("image is not a valid image reference: " + image);
		}
		if (allowed.contains("*")) {
			return;
		}
		String lower = reference.toLowerCase(Locale.ROOT);
		for (String entry : allowed) {
			if (matches(lower, entry)) {
				return;
			}
		}
		throw new ImageNotAllowedException("Images from " + registryAndRepository(reference)
				+ " are not allowed; allowed: " + String.join(", ", allowed));
	}

	public List<String> allowed() {
		return allowed;
	}

	/** The reference with Docker's defaults made explicit: registry and, on Docker Hub, library/. */
	static String normalize(String image) {
		String reference = image == null ? "" : image.trim();
		int slash = reference.indexOf('/');
		if (slash < 0) {
			return "docker.io/library/" + reference;
		}
		String first = reference.substring(0, slash);
		boolean isRegistry = first.contains(".") || first.contains(":") || first.equals("localhost");
		if (!isRegistry) {
			return "docker.io/" + reference;
		}
		if (first.equals("index.docker.io") || first.equals("registry-1.docker.io")) {
			String rest = reference.substring(slash + 1);
			return "docker.io/" + (rest.contains("/") ? rest : "library/" + rest);
		}
		return reference;
	}

	private static boolean matches(String reference, String entry) {
		if (!reference.startsWith(entry)) {
			return false;
		}
		if (entry.endsWith("/")) {
			return true;
		}
		// A repository: only its own tags and digests.
		return reference.length() > entry.length() && (reference.charAt(entry.length()) == ':'
				|| reference.charAt(entry.length()) == '@');
	}

	private static String registryAndRepository(String reference) {
		String withoutDigest = reference.split("@", 2)[0];
		int lastSlash = withoutDigest.lastIndexOf('/');
		int tag = withoutDigest.indexOf(':', lastSlash + 1);
		return tag < 0 ? withoutDigest : withoutDigest.substring(0, tag);
	}
}
