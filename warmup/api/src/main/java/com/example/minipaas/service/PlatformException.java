package com.example.minipaas.service;

/**
 * A request that cannot be served as asked, with the API error code to answer with. Used by the
 * application and add-on endpoints instead of one exception class per case.
 */
public class PlatformException extends RuntimeException {

	public enum Kind {
		INVALID,
		NOT_FOUND,
		CONFLICT
	}

	private final Kind kind;
	private final String code;

	public PlatformException(Kind kind, String code, String message) {
		super(message);
		this.kind = kind;
		this.code = code;
	}

	static PlatformException invalid(String code, String message) {
		return new PlatformException(Kind.INVALID, code, message);
	}

	static PlatformException notFound(String code, String message) {
		return new PlatformException(Kind.NOT_FOUND, code, message);
	}

	static PlatformException conflict(String code, String message) {
		return new PlatformException(Kind.CONFLICT, code, message);
	}

	public Kind kind() {
		return kind;
	}

	public String code() {
		return code;
	}
}
