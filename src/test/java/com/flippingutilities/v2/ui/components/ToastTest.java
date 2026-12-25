package com.flippingutilities.v2.ui.components;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ToastTest
{
	@Test
	public void aLongMessageStaysUntilItCanBeRead()
	{
		assertEquals(Toast.SHOW_MS, Toast.showMs("Novitas restored"));
		assertEquals(Toast.SHOW_MS, Toast.showMs(null));
		String refused = "New Name.json lacks 4 trades 2.0 has from it, and there is no readable copy with them; nothing changed. "
			+ "\"Add my 2.0 trades to it\" (Settings, Backup and data, Go back to 1.x) puts them back";
		assertTrue(Toast.showMs(refused) >= 14_000);
	}
}
