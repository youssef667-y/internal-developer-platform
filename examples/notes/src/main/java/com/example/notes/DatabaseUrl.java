package com.example.notes;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/**
 * A connection string as the platform gives it, {@code postgresql://user:password@host:port/db?params},
 * split into what JDBC needs: the driver does not accept credentials inside the URL's authority.
 */
record DatabaseUrl(String jdbcUrl, String username, String password) {

	static DatabaseUrl parse(String url) {
		if (url == null || url.isBlank()) {
			throw new IllegalStateException("DATABASE_URL is not set: give the service a database in its needs");
		}
		URI uri = URI.create(url);
		if (!"postgresql".equals(uri.getScheme()) && !"postgres".equals(uri.getScheme())) {
			throw new IllegalStateException("DATABASE_URL must start with postgresql://");
		}
		String userInfo = uri.getRawUserInfo();
		if (userInfo == null || !userInfo.contains(":")) {
			throw new IllegalStateException("DATABASE_URL has no user and password");
		}
		int colon = userInfo.indexOf(':');
		String port = uri.getPort() == -1 ? "" : ":" + uri.getPort();
		String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
		return new DatabaseUrl(
				"jdbc:postgresql://" + uri.getHost() + port + uri.getRawPath() + query,
				decode(userInfo.substring(0, colon)),
				decode(userInfo.substring(colon + 1)));
	}

	private static String decode(String value) {
		return URLDecoder.decode(value, StandardCharsets.UTF_8);
	}

	/** Never print the password. */
	@Override
	public String toString() {
		return "DatabaseUrl[" + jdbcUrl + ", user " + username + "]";
	}
}
