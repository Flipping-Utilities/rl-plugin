package com.flippingutilities.ui.flipping;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.ui.EdtGate;
import org.junit.After;
import org.junit.Test;

import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;
import java.awt.Container;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.Assert.*;

/**
 * The flipping tab is driven from the client thread (GE highlight, new offers). The highlight flag is set on the EDT,
 * so it must also be read and cleared there; the items keep being read on the calling thread.
 */
public class FlippingPanelThreadingTest
{
	private final StubPlugin plugin = new StubPlugin();

	@After
	public void tearDown()
	{
		plugin.executor.shutdownNow();
	}

	@Test
	public void dehighlightFromTheClientThreadClearsTheFlagOnTheEdt() throws Exception
	{
		FlippingPanel panel = panel();
		SwingUtilities.invokeAndWait(() -> panel.setItemHighlighted(true));

		try (EdtGate gate = EdtGate.hold())
		{
			panel.dehighlightItem();
			assertTrue("the highlight flag was cleared off the EDT", panel.isItemHighlighted());
			assertSame("the items are read on the calling thread", Thread.currentThread(), plugin.itemsReadOn);
		}

		SwingUtilities.invokeAndWait(() -> assertFalse(panel.isItemHighlighted()));
	}

	@Test
	public void newOfferFromTheClientThreadReadsItemsThereAndRebuildsOnTheEdt() throws Exception
	{
		FlippingPanel panel = panel();
		OfferEvent offer = new OfferEvent();
		offer.setItemId(4151);
		SwingUtilities.invokeAndWait(() -> panel.setItemHighlighted(true));

		try (EdtGate gate = EdtGate.hold())
		{
			//queued before the offer: the highlight guard must see it, as it is checked on the EDT where the flag lives
			SwingUtilities.invokeLater(() -> panel.setItemHighlighted(false));
			panel.onNewOfferEventRebuild(offer);
			assertSame("the items are read on the calling thread", Thread.currentThread(), plugin.itemsReadOn);
		}

		//rebuild() runs later still; the rebuilt list holds the two spacing struts around the (empty) items
		SwingUtilities.invokeAndWait(() -> { });
		SwingUtilities.invokeAndWait(() -> assertEquals(2, itemsPanel(panel).getComponentCount()));
	}

	private static Container itemsPanel(FlippingPanel panel)
	{
		JScrollPane scroll = (JScrollPane) panel.flippingItemContainer.getComponent(0);
		return (Container) ((Container) scroll.getViewport().getView()).getComponent(0);
	}

	private FlippingPanel panel() throws Exception
	{
		FlippingPanel[] panel = new FlippingPanel[1];
		SwingUtilities.invokeAndWait(() -> panel[0] = new FlippingPanel(plugin));
		return panel[0];
	}

	private static class StubPlugin extends FlippingPlugin
	{
		final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
		volatile Thread itemsReadOn;

		@Override
		public ScheduledExecutorService getExecutor()
		{
			return executor;
		}

		@Override
		public List<FlippingItem> viewItemsForCurrentView()
		{
			itemsReadOn = Thread.currentThread();
			return Collections.emptyList();
		}
	}
}
