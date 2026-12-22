package com.example.minipaas.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.minipaas.provider.site.SiteFile;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

class SiteArchiveTest {

	@Test
	void readsABuildWithItsIndexAtTheRoot() {
		SiteArchive.Contents contents = read(zip(Map.of(
				"index.html", "<html></html>",
				"assets/index-1a2b3c.js", "console.log(1)",
				"favicon.svg", "<svg/>")));

		assertThat(contents.files()).extracting(SiteFile::path)
				.containsExactlyInAnyOrder("index.html", "assets/index-1a2b3c.js", "favicon.svg");
		assertThat(contents.totalBytes()).isEqualTo(13 + 14 + 6);
		SiteFile index = file(contents, "index.html");
		assertThat(index.contentType()).isEqualTo("text/html; charset=utf-8");
		assertThat(index.cacheControl()).as("revalidated, so a deploy shows at once").isEqualTo("no-cache");
		SiteFile script = file(contents, "assets/index-1a2b3c.js");
		assertThat(script.contentType()).isEqualTo("text/javascript; charset=utf-8");
		assertThat(script.cacheControl()).isEqualTo("public, max-age=31536000, immutable");
		assertThat(file(contents, "favicon.svg").contentType()).isEqualTo("image/svg+xml");
	}

	@Test
	void removesASingleTopLevelFolderAndSkipsSystemFiles() {
		Map<String, String> entries = new LinkedHashMap<>();
		entries.put("dist/index.html", "<html></html>");
		entries.put("dist/assets/app.css", "body{}");
		entries.put("dist/.DS_Store", "x");
		entries.put("__MACOSX/dist/._index.html", "x");
		SiteArchive.Contents contents = read(zip(entries));

		assertThat(contents.files()).extracting(SiteFile::path).containsExactly("index.html", "assets/app.css");
	}

	@Test
	void refusesBuildsWithoutAnIndex() {
		assertThatThrownBy(() -> read(zip(Map.of("app.js", "x"))))
				.isInstanceOf(PlatformException.class)
				.hasMessageContaining("no index.html");
		assertThatThrownBy(() -> read(zip(Map.of("dist/index.html", "x", "other/app.js", "y"))))
				.as("two top-level folders: which one is the site?")
				.hasMessageContaining("no index.html");
	}

	@Test
	void refusesPathsThatCouldEscapeTheSite() {
		for (String path : new String[] {"../index.html", "a/../../index.html", "/etc/passwd", "a\\..\\b", "C:/x",
				"a//b", "./index.html"}) {
			assertThatThrownBy(() -> read(zip(Map.of("index.html", "x", path, "y")))).as(path)
					.isInstanceOf(PlatformException.class)
					.hasMessageContaining("unsafe path");
		}
	}

	@Test
	void refusesWhatIsNotAZipAndArchivesThatUnpackTooFar() {
		assertThatThrownBy(() -> read("just some text".getBytes(StandardCharsets.UTF_8)))
				.isInstanceOf(PlatformException.class)
				.hasMessageContaining("not a zip archive");

		byte[] bomb = zip(Map.of("index.html", "x", "big.bin", "0".repeat((int) SiteArchive.MAX_TOTAL_BYTES)));
		assertThat(bomb.length).as("compresses to almost nothing").isLessThan(1024 * 1024);
		assertThatThrownBy(() -> read(bomb)).hasMessageContaining("unpacks to more than 100 MB");
	}

	@Test
	void refusesTooManyFiles() {
		Map<String, String> entries = new LinkedHashMap<>();
		entries.put("index.html", "x");
		for (int i = 0; i < SiteArchive.MAX_FILES; i++) {
			entries.put("f" + i + ".txt", "x");
		}
		assertThatThrownBy(() -> read(zip(entries))).hasMessageContaining("more than " + SiteArchive.MAX_FILES + " files");
	}

	private static SiteArchive.Contents read(byte[] archive) {
		return SiteArchive.read(new ByteArrayInputStream(archive));
	}

	private static SiteFile file(SiteArchive.Contents contents, String path) {
		return contents.files().stream().filter(file -> file.path().equals(path)).findFirst().orElseThrow();
	}

	static byte[] zip(Map<String, String> entries) {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			for (Map.Entry<String, String> entry : entries.entrySet()) {
				zip.putNextEntry(new ZipEntry(entry.getKey()));
				zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
				zip.closeEntry();
			}
		} catch (IOException impossible) {
			throw new IllegalStateException(impossible);
		}
		return bytes.toByteArray();
	}
}
