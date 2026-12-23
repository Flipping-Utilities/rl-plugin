package com.flippingutilities.v2.storage;

import java.io.IOException;

/**
 * An account's new folder is complete and couldn't take its place: a file of it is held open, or somebody keeps creating the folder.
 * Nothing is wrong with the history, so the same can work at another time.
 */
public final class NotInPlaceException extends IOException
{
	public NotInPlaceException(String message, Throwable cause)
	{
		super(message, cause);
	}
}
