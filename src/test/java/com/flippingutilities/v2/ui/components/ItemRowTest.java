package com.flippingutilities.v2.ui.components;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.awt.event.KeyEvent;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/** The row every list uses: reachable and usable from the keyboard, and named for screen readers. */
public class ItemRowTest
{
	@Test
	public void aClickableRowIsAKeyboardStopThatEnterAndSpaceClick()
	{
		ItemRow row = new ItemRow(null);
		assertFalse("a row that does nothing is no Tab stop", row.isFocusable());
		AtomicInteger clicks = new AtomicInteger();
		row.onClick(clicks::incrementAndGet);
		assertTrue(row.isFocusable());
		for (int key : new int[]{KeyEvent.VK_ENTER, KeyEvent.VK_SPACE, KeyEvent.VK_A})
		{
			KeyEvent e = new KeyEvent(row, KeyEvent.KEY_PRESSED, 0, 0, key, KeyEvent.CHAR_UNDEFINED);
			for (java.awt.event.KeyListener l : row.getKeyListeners())
			{
				l.keyPressed(e);
			}
		}
		assertEquals(2, clicks.get());
		row.onClick(null);
		assertFalse(row.isFocusable());
	}

	@Test
	public void theAccessibleNameIsThePaintedText()
	{
		ItemRow row = new ItemRow(null);
		row.setName(Collections.singletonList(Seg.of("Abyssal whip", Theme.TEXT)));
		row.setSub(Arrays.asList(Seg.of("3 flips", Theme.DIM), Seg.of(" · 4.1%", Theme.DIM)));
		row.setRight(Collections.singletonList(Seg.of("+1.20M", Theme.GAIN)), Collections.emptyList());
		assertEquals("Abyssal whip, 3 flips · 4.1%, +1.20M", row.getAccessibleContext().getAccessibleName());
		row.setDashed("Empty slot");
		assertEquals("Empty slot", row.getAccessibleContext().getAccessibleName());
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
