package com.flippingutilities.controller;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * The sidebar's session reset undo fails when nothing was put back, so the controller's toast says "Couldn't undo"
 * instead of "Undone" (SidebarController.undo turns a thrown undo into that toast).
 */
public class SessionUndoTest
{
	@Test
	public void anUndoThatRestoredNothingFails()
	{
		SidebarV2.sessionUndo(() -> true).run();
		try
		{
			// logged out (or into another account) since the reset
			SidebarV2.sessionUndo(() -> false).run();
			fail("nothing was restored");
		}
		catch (IllegalStateException e)
		{
			assertEquals("Log in on that account to undo", e.getMessage());
		}
	}
}
