package com.bencodez.advancedcore.api.user;

/** A server-thread read found that the player's shared data is still being loaded. */
public class UserDataLoadingException extends IllegalStateException {
	private static final long serialVersionUID = 1L;

	public UserDataLoadingException() {
		super("Shared user data is still loading; defer this read until cache population completes");
	}
}
