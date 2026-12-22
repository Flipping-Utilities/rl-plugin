package com.flippingutilities.v2.data.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.v2.data.DataModel;
import java.awt.Component;
import java.awt.Container;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.swing.JLabel;
import javax.swing.SwingUtilities;
import org.junit.Test;

/** The Data screen never asks the model for the 1.x file on the EDT (2.0 reads it from the ledger, blocking). */
public class DataScreenTest
{
	private static final class Recording extends SampleDataModel
	{
		final AtomicInteger reads = new AtomicInteger();
		final AtomicBoolean onEdt = new AtomicBoolean();

		Recording()
		{
			super(true);
		}

		@Override
		public V1File v1File(DataModel.Account account)
		{
			reads.incrementAndGet();
			if (SwingUtilities.isEventDispatchThread())
			{
				onEdt.set(true);
			}
			return super.v1File(account);
		}
	}

	@Test
	public void theOneXFileIsReadInTheBackgroundAndFilledIn() throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		Recording model = new Recording();
		Deque<Runnable> background = new ArrayDeque<>();
		DataScreen[] screen = new DataScreen[1];
		SwingUtilities.invokeAndWait(() -> screen[0] = new DataScreen(model, background::add, null));
		String[] text = new String[1];
		SwingUtilities.invokeAndWait(() -> text[0] = text(screen[0]));
		assertTrue(text[0], text[0].contains("checking…"));
		assertEquals(0, model.reads.get());

		while (!background.isEmpty())
		{
			background.poll().run(); // the worker
		}
		SwingUtilities.invokeAndWait(() -> { }); // the result lands on the EDT and the screen redraws
		SwingUtilities.invokeAndWait(() -> text[0] = text(screen[0]));
		assertFalse(text[0], text[0].contains("checking…"));
		assertTrue(text[0], text[0].contains("kept up to date"));
		assertEquals(1, model.reads.get());
		assertFalse(model.onEdt.get());

		// showing the screen again reads it again, keeping the last status on screen meanwhile
		SwingUtilities.invokeAndWait(() -> {
			screen[0].rebuild();
			text[0] = text(screen[0]);
		});
		assertTrue(text[0], text[0].contains("kept up to date"));
		assertEquals(1, background.size());
	}

	private static String text(Component c)
	{
		StringBuilder sb = new StringBuilder();
		if (c instanceof JLabel)
		{
			sb.append(((JLabel) c).getText()).append('\n');
		}
		if (c instanceof DataLayout.FixedWrapText)
		{
			sb.append(((DataLayout.FixedWrapText) c).text()).append('\n');
		}
		if (c instanceof Container)
		{
			for (Component child : ((Container) c).getComponents())
			{
				sb.append(text(child));
			}
		}
		return sb.toString();
	}
}
