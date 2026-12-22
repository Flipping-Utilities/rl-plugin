package com.flippingutilities.ui.slots;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.ui.EdtGate;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import javax.swing.JLabel;
import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.Container;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** The slots tab is told about offers on the client thread; its swing components must only change on the EDT. */
public class SlotsPanelThreadingTest
{
	@Test
	public void offerFromTheClientThreadChangesTheSlotOnTheEdt() throws Exception
	{
		SlotsPanel[] panel = new SlotsPanel[1];
		SwingUtilities.invokeAndWait(() -> panel[0] = new SlotsPanel(new FlippingPlugin(), null));
		SlotPanel slot = firstSlot(panel[0]);
		OfferEvent buy = offer(0, 4151, GrandExchangeOfferState.BUYING);
		SwingUtilities.invokeAndWait(() -> {
			slot.offerEvent = buy;
			slot.update(null, "Abyssal whip", buy);
		});

		OfferEvent collected = offer(0, 0, GrandExchangeOfferState.EMPTY);
		try (EdtGate gate = EdtGate.hold())
		{
			panel[0].update(collected);
			assertTrue("the slot was changed off the EDT", slot.isVisible());
			assertEquals(4151, slot.itemId);
		}

		SwingUtilities.invokeAndWait(() -> {
			assertFalse(slot.isVisible());
			assertEquals(0, slot.itemId);
			assertNotSame("the panel keeps its own copy: the pipeline keeps changing the event", collected, slot.offerEvent);
			assertTrue(slot.offerEvent.isCausedByEmptySlot());
		});
	}

	@Test
	public void timerFromTheClientThreadIsSetOnTheEdt() throws Exception
	{
		SlotsPanel[] panel = new SlotsPanel[1];
		SwingUtilities.invokeAndWait(() -> panel[0] = new SlotsPanel(new FlippingPlugin(), null));
		SlotPanel slot = firstSlot(panel[0]);
		OfferEvent buy = offer(0, 4151, GrandExchangeOfferState.BUYING);
		SwingUtilities.invokeAndWait(() -> slot.offerEvent = buy);
		boolean[] changedOffEdt = {false};
		labels(slot).forEach(label -> label.addPropertyChangeListener("text", event -> {
			if (!SwingUtilities.isEventDispatchThread())
			{
				changedOffEdt[0] = true;
			}
		}));

		try (EdtGate gate = EdtGate.hold())
		{
			panel[0].updateTimerDisplays(0, "1:23");
		}
		assertFalse("a label was changed off the EDT", changedOffEdt[0]);
		SwingUtilities.invokeAndWait(() ->
			assertTrue(labels(slot).stream().anyMatch(label -> "1:23".equals(label.getText()))));
	}

	private static List<JLabel> labels(Container root)
	{
		List<JLabel> labels = new ArrayList<>();
		for (Component child : root.getComponents())
		{
			if (child instanceof JLabel)
			{
				labels.add((JLabel) child);
			}
			if (child instanceof Container)
			{
				labels.addAll(labels((Container) child));
			}
		}
		return labels;
	}

	private static SlotPanel firstSlot(Container root)
	{
		for (Component child : root.getComponents())
		{
			if (child instanceof SlotPanel)
			{
				return (SlotPanel) child;
			}
			if (child instanceof Container)
			{
				SlotPanel found = firstSlot((Container) child);
				if (found != null)
				{
					return found;
				}
			}
		}
		return null;
	}

	private static OfferEvent offer(int slot, int itemId, GrandExchangeOfferState state)
	{
		OfferEvent offer = new OfferEvent();
		offer.setSlot(slot);
		offer.setItemId(itemId);
		offer.setState(state);
		offer.setBuy(state == GrandExchangeOfferState.BUYING);
		offer.setTotalQuantityInTrade(itemId == 0 ? 0 : 10);
		offer.setCurrentQuantityInTrade(0);
		offer.setListedPrice(itemId == 0 ? 0 : 1_500_000);
		offer.setTime(Instant.now());
		return offer;
	}
}
