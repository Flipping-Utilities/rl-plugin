package com.flippingutilities.v2.ui.components;

import java.awt.event.KeyEvent;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The row of Holdings and the search: usable from the keyboard, and named for screen readers. */
public class ItemLineTest
{
	@Test
	public void aRowWithAnActionIsAKeyboardStopThatEnterAndSpacePress()
	{
		ItemLine row = new ItemLine(null);
		assertFalse("a row that does nothing is no Tab stop", row.isFocusable());
		AtomicInteger presses = new AtomicInteger();
		row.onPress(presses::incrementAndGet);
		assertTrue(row.isFocusable());
		for (int key : new int[]{KeyEvent.VK_ENTER, KeyEvent.VK_SPACE, KeyEvent.VK_A})
		{
			KeyEvent e = new KeyEvent(row, KeyEvent.KEY_PRESSED, 0, 0, key, KeyEvent.CHAR_UNDEFINED);
			Arrays.stream(row.getKeyListeners()).forEach(l -> l.keyPressed(e));
		}
		assertEquals(2, presses.get());
		row.onPress(null);
		assertFalse(row.isFocusable());
	}

	@Test
	public void itsNameSaysWhatItShows()
	{
		ItemLine row = new ItemLine(null);
		row.set(ItemLine.Model.builder().itemId(4151).name("Abyssal whip").spoken("3 at 100,000").build());
		assertEquals("Abyssal whip, 3 at 100,000", row.getAccessibleContext().getAccessibleName());
	}

	/** A name too long for the narrowest sidebar goes on under itself at a space, whole. */
	@Test
	public void longNamesBreakAtASpace()
	{
		ItemLine row = new ItemLine(null);
		assertEquals("Abyssal whip".length(), row.breakOf("Abyssal whip"));
		String name = "Trailblazer reloaded relic hunter (t1) armour set";
		int at = row.breakOf(name);
		assertTrue(at + "", at > 10 && at < name.length());
		assertEquals(' ', name.charAt(at));
	}

	@Test
	public void buttonsAreNamedByTheirText()
	{
		FlatButton b = FlatButton.link("Show 50 more", null);
		assertEquals("Show 50 more", b.getAccessibleContext().getAccessibleName());
		b.setText("Show 20 more");
		assertEquals("Show 20 more", b.getAccessibleContext().getAccessibleName());
	}
}
