package com.example.minipaas.service;

/**
 * Who is making the current request, as written to the audit log: the user's name.
 */
public interface CurrentActor {

	String name();
}
