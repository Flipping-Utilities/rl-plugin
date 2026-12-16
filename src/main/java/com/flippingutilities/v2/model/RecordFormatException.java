package com.flippingutilities.v2.model;

/**
 * A line that isn't a valid record (torn tail, corrupt JSON, missing required key, wrong type). Readers skip and
 * count such lines; they never fail a whole load.
 */
public class RecordFormatException extends RuntimeException
{
	public RecordFormatException(String message)
	{
		super(message);
	}

	public RecordFormatException(String message, Throwable cause)
	{
		super(message, cause);
	}
}
