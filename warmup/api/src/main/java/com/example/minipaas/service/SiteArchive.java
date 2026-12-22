package com.example.minipaas.service;

import com.example.minipaas.provider.site.SiteFile;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

/**
 * Reads a static site's build from a zip archive (ADR 0024): what {@code npm run build} produces,
 * zipped either with {@code index.html} at the root or inside one top-level folder such as
 * {@code dist/}, which is then removed.
 *
 * <p>Nothing is trusted: paths that could escape the site ({@code ..}, absolute paths, backslashes),
 * duplicate paths, too many files and too many bytes once unpacked are refused while reading, so a
 * small archive cannot unpack into gigabytes. Hidden system files ({@code __MACOSX/},
 * {@code .DS_Store}) are skipped.
 *
 * <p>Files under {@code assets/} (where Vite puts content-hashed names) are cached for a year;
 * everything else, {@code index.html} first, is revalidated on every request.
 */
final class SiteArchive {

	static final int MAX_FILES = 2000;
	static final long MAX_TOTAL_BYTES = 100L * 1024 * 1024;
	static final String INDEX = "index.html";
	static final String IMMUTABLE = "public, max-age=31536000, immutable";
	static final String REVALIDATE = "no-cache";

	private static final Pattern SAFE_SEGMENT = Pattern.compile("[^\\x00-\\x1f\\x7f]+");
	private static final Map<String, String> CONTENT_TYPES = Map.ofEntries(
			Map.entry("html", "text/html; charset=utf-8"),
			Map.entry("htm", "text/html; charset=utf-8"),
			Map.entry("css", "text/css; charset=utf-8"),
			Map.entry("js", "text/javascript; charset=utf-8"),
			Map.entry("mjs", "text/javascript; charset=utf-8"),
			Map.entry("json", "application/json"),
			Map.entry("map", "application/json"),
			Map.entry("webmanifest", "application/manifest+json"),
			Map.entry("txt", "text/plain; charset=utf-8"),
			Map.entry("xml", "application/xml"),
			Map.entry("svg", "image/svg+xml"),
			Map.entry("png", "image/png"),
			Map.entry("jpg", "image/jpeg"),
			Map.entry("jpeg", "image/jpeg"),
			Map.entry("gif", "image/gif"),
			Map.entry("webp", "image/webp"),
			Map.entry("avif", "image/avif"),
			Map.entry("ico", "image/x-icon"),
			Map.entry("woff", "font/woff"),
			Map.entry("woff2", "font/woff2"),
			Map.entry("ttf", "font/ttf"),
			Map.entry("otf", "font/otf"),
			Map.entry("wasm", "application/wasm"),
			Map.entry("pdf", "application/pdf"),
			Map.entry("mp4", "video/mp4"),
			Map.entry("webm", "video/webm"),
			Map.entry("mp3", "audio/mpeg"));

	/** The files of one build. */
	record Contents(List<SiteFile> files, long totalBytes) {
	}

	private SiteArchive() {
	}

	static Contents read(InputStream input) {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		long total = 0;
		try (ZipInputStream zip = new ZipInputStream(input)) {
			ZipEntry entry;
			while ((entry = zip.getNextEntry()) != null) {
				if (entry.isDirectory()) {
					continue;
				}
				String path = normalize(entry.getName());
				if (path == null) {
					continue;
				}
				if (entries.containsKey(path)) {
					throw invalid("The archive contains " + path + " twice");
				}
				if (entries.size() >= MAX_FILES) {
					throw invalid("The archive has more than " + MAX_FILES + " files");
				}
				byte[] content = readLimited(zip, MAX_TOTAL_BYTES - total);
				total += content.length;
				entries.put(path, content);
			}
		} catch (ZipException malformed) {
			throw invalid("The upload is not a valid zip archive: " + malformed.getMessage());
		} catch (IOException unreadable) {
			throw invalid("The archive could not be read: " + unreadable.getMessage());
		}
		if (entries.isEmpty()) {
			throw invalid("The upload is not a zip archive, or it contains no files");
		}

		String prefix = commonFolderWithIndex(entries.keySet());
		List<SiteFile> files = new ArrayList<>();
		for (Map.Entry<String, byte[]> file : entries.entrySet()) {
			String path = file.getKey().substring(prefix.length());
			files.add(new SiteFile(path, contentType(path), cacheControl(path), file.getValue()));
		}
		if (files.stream().noneMatch(file -> INDEX.equals(file.path()))) {
			throw invalid("The archive has no " + INDEX + " at its root, or inside a single top-level folder such as dist/");
		}
		return new Contents(List.copyOf(files), total);
	}

	static String contentType(String path) {
		int dot = path.lastIndexOf('.');
		int slash = path.lastIndexOf('/');
		if (dot <= slash + 1) {
			return "application/octet-stream";
		}
		return CONTENT_TYPES.getOrDefault(path.substring(dot + 1).toLowerCase(Locale.ROOT), "application/octet-stream");
	}

	static String cacheControl(String path) {
		return path.startsWith("assets/") ? IMMUTABLE : REVALIDATE;
	}

	/**
	 * The entry's path inside the site, or null to skip it.
	 *
	 * @throws PlatformException for a path that could escape the site
	 */
	private static String normalize(String name) {
		if (name.contains("\\") || name.startsWith("/") || (name.length() > 1 && name.charAt(1) == ':')) {
			throw invalid("The archive contains an unsafe path: " + name);
		}
		String[] segments = name.split("/", -1);
		Set<String> seen = new HashSet<>();
		for (String segment : segments) {
			if (segment.isEmpty() || segment.equals(".") || segment.equals("..") || !SAFE_SEGMENT.matcher(segment).matches()) {
				throw invalid("The archive contains an unsafe path: " + name);
			}
			seen.add(segment);
		}
		if (seen.contains("__MACOSX") || name.endsWith(".DS_Store") || name.endsWith("Thumbs.db")) {
			return null;
		}
		return name;
	}

	/**
	 * The single top-level folder holding everything, when {@code index.html} is inside it rather
	 * than at the root; otherwise the empty string.
	 */
	private static String commonFolderWithIndex(Set<String> paths) {
		if (paths.contains(INDEX)) {
			return "";
		}
		String first = paths.iterator().next();
		int slash = first.indexOf('/');
		if (slash < 0) {
			return "";
		}
		String folder = first.substring(0, slash + 1);
		boolean allInside = paths.stream().allMatch(path -> path.startsWith(folder));
		return allInside && paths.contains(folder + INDEX) ? folder : "";
	}

	private static byte[] readLimited(InputStream entry, long remaining) throws IOException {
		ByteArrayOutputStream content = new ByteArrayOutputStream();
		byte[] buffer = new byte[8192];
		long read = 0;
		int count;
		while ((count = entry.read(buffer)) != -1) {
			read += count;
			if (read > remaining) {
				throw invalid("The archive unpacks to more than " + (MAX_TOTAL_BYTES / (1024 * 1024)) + " MB");
			}
			content.write(buffer, 0, count);
		}
		return content.toByteArray();
	}

	private static PlatformException invalid(String message) {
		return PlatformException.invalid("INVALID_ARCHIVE", message);
	}
}
