package com.flippingutilities.ui.gehistorytab;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.v2.data.GeHistoryDedup;
import com.flippingutilities.v2.data.GeHistoryImport;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.widgets.Widget;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.ui.ColorScheme;
import org.junit.Test;

import javax.swing.SwingUtilities;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.Assert.*;

/**
 * Ticking a GE history entry in the side panel colors the matching game widgets. The tick runs on the EDT, and game
 * widgets may only be changed on the client thread.
 */
public class GeHistoryTabWidgetThreadTest
{
	@Test
	public void tickingAnEntryColorsItsWidgetsOnTheClientThread() throws Exception
	{
		QueuedClientThread clientThread = new QueuedClientThread();
		FlippingPlugin plugin = new FlippingPlugin()
		{
			@Override
			public ClientThread getClientThread()
			{
				return clientThread;
			}
		};
		GeHistoryImport importer = new GeHistoryImport()
		{
			@Override
			public List<GeHistoryDedup.Key> recentTracked(int limit)
			{
				return Collections.emptyList();
			}

			@Override
			public void add(List<OfferEvent> offers)
			{
			}
		};
		Map<Integer, Integer> colors = new ConcurrentHashMap<>();
		Widget[] widgets = new Widget[6];
		for (int i = 0; i < widgets.length; i++)
		{
			widgets[i] = widget(i, colors);
		}
		GeHistoryTabPanel[] panel = new GeHistoryTabPanel[1];
		SwingUtilities.invokeAndWait(() -> panel[0] = new GeHistoryTabPanel(plugin, importer));

		//an untracked entry comes ticked, which colors its name, quantity and price widgets
		panel[0].rebuild(Collections.singletonList(boughtWhip()), Collections.singletonList(Collections.emptyList()),
			widgets, false);
		SwingUtilities.invokeAndWait(() -> { });

		assertTrue("a widget was changed on the EDT", colors.isEmpty());
		clientThread.drain();
		int price = ColorScheme.GRAND_EXCHANGE_PRICE.getRGB();
		assertEquals(3, colors.size());
		assertEquals(Integer.valueOf(price), colors.get(2));
		assertEquals(Integer.valueOf(price), colors.get(3));
		assertEquals(Integer.valueOf(price), colors.get(5));
	}

	private static OfferEvent boughtWhip()
	{
		OfferEvent offer = new OfferEvent();
		offer.setItemId(4151);
		offer.setItemName("Abyssal whip");
		offer.setBuy(true);
		offer.setState(GrandExchangeOfferState.BOUGHT);
		offer.setCurrentQuantityInTrade(1);
		offer.setTotalQuantityInTrade(1);
		offer.setPrice(1_500_000);
		offer.setTime(Instant.now());
		return offer;
	}

	/** A widget that only records the text color set on it. */
	private static Widget widget(int index, Map<Integer, Integer> colors)
	{
		return (Widget) Proxy.newProxyInstance(Widget.class.getClassLoader(), new Class<?>[]{Widget.class},
			(proxy, method, args) -> {
				if (method.getName().equals("setTextColor"))
				{
					colors.put(index, (Integer) args[0]);
					return proxy;
				}
				if (method.getReturnType() == boolean.class)
				{
					return false;
				}
				if (method.getReturnType() == int.class)
				{
					return 0;
				}
				return null;
			});
	}

	private static class QueuedClientThread extends ClientThread
	{
		final Queue<Runnable> callbacks = new ArrayDeque<>();

		@Override
		public synchronized void invokeLater(Runnable callback)
		{
			callbacks.add(callback);
		}

		@Override
		public synchronized void invoke(Runnable callback)
		{
			callbacks.add(callback);
		}

		synchronized void drain()
		{
			while (!callbacks.isEmpty())
			{
				callbacks.remove().run();
			}
		}
	}
}
