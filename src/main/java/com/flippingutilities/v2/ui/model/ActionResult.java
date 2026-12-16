package com.flippingutilities.v2.ui.model;

import lombok.Value;

/**
 * The outcome of an edit: the toast message and how to undo it. Every edit is a saved decision and can be undone
 * (UX: undo toasts instead of confirm dialogs).
 */
@Value
public class ActionResult
{
	boolean ok;
	String message;
	/** Runs on the sidebar worker; null when the action can't be undone (e.g. it failed). */
	Runnable undo;

	public static ActionResult done(String message, Runnable undo)
	{
		return new ActionResult(true, message, undo);
	}

	public static ActionResult failed(String message)
	{
		return new ActionResult(false, message, null);
	}
}
