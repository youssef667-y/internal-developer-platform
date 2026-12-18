package com.example.minipaas.service;

public class ImageNotAllowedException extends RuntimeException {

	public ImageNotAllowedException(String message) {
		super(message);
	}
}
