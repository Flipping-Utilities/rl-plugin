package com.flippingutilities.v2.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import com.flippingutilities.itemview.ItemCatalog;
import com.flippingutilities.itemview.RuneLiteItemCatalog;
import com.flippingutilities.v2.ui.model.SearchHit;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.swing.SwingUtilities;
import net.runelite.api.Client;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.game.ItemManager;
import net.runelite.http.api.item.ItemPrice;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The search as the plugin runs it: on a reading thread of the sidebar, over RuneLite's own item manager, whose client
 * throws an {@link AssertionError} at any call off the client thread (as it does with assertions on).
 */
public class SearchThreadTest
{
	private static final long NOW = Instant.parse("2026-12-15T19:30:00Z").toEpochMilli();

	private final ExecutorService loads = Executors.newFixedThreadPool(2);
	private ItemManager items;
	private ItemCatalog catalog;
	private SidebarPanel panel;

	@Before
	public void setUp() throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		items = itemManager("Rune 2h sword", "Rune scimitar", "Dragon 2h sword", "Abyssal whip");
		catalog = new RuneLiteItemCatalog(items, id -> 0);
		SwingUtilities.invokeAndWait(() ->
		{
			ZoneId zone = ZoneId.of("America/Toronto");
			SampleSidebarData data = SampleSidebarData.novitas(NOW, zone).whatsNew(false).migrationConfirmed(true);
			SidebarSources sources = SidebarSources.builder().live(data).ledger(data).unresolved(data).migration(data)
				.actions(data).catalog((q, max) -> catalog.search(q, max)).version(data::version)
				.clock(Clock.fixed(Instant.ofEpochMilli(NOW), zone)).build();
			panel = new SidebarPanel(new SidebarController(sources, new SidebarViewState(), null, loads, loads,
				SwingUtilities::invokeLater), null);
			panel.setSize(242, 900);
		});
	}

	@After
	public void tearDown()
	{
		loads.shutdownNow();
	}

	@Test
	public void whatIsTypedIsFoundOffTheClientThread() throws Exception
	{
		assertEquals(Collections.singletonList("Rune 2h sword"), type("rune 2h"));
		assertNull(search().trouble());
	}

	/** Anything thrown there: a message, and the next search works. */
	@Test
	public void aSearchThatThrowsSaysSoAndTheNextOneWorks() throws Exception
	{
		ItemCatalog working = catalog;
		type("rune");
		catalog = (q, max) ->
		{
			items.getItemStats(1000); // what the search did in the first 2.0 builds
			return Collections.emptyList();
		};
		assertEquals("not the rows of what was typed before", Collections.emptyList(), type("rune 2h"));
		assertEquals(SidebarController.NOT_READ, search().trouble());
		catalog = working;
		assertEquals(Collections.singletonList("Rune 2h sword"), type("rune 2h s"));
		assertNull(search().trouble());
	}

	/** The rest of the item manager isn't for these threads; if this ever passes the tests above prove nothing. */
	@Test
	public void theItemManagerHereIsAsStrictAsTheClients()
	{
		try
		{
			items.getItemStats(1000);
		}
		catch (AssertionError e)
		{
			return;
		}
		fail("getItemStats worked off the client thread");
	}

	private SearchScreen search()
	{
		return panel.screen(SidebarPanel.SEARCH);
	}

	private List<String> type(String q) throws Exception
	{
		SwingUtilities.invokeAndWait(() -> panel.searchField().setText(q));
		// what was typed is read, shown, and what that asked for in turn
		for (int i = 0; i < 4; i++)
		{
			loads.invokeAll(Arrays.asList(() -> pause(), () -> pause()));
			SwingUtilities.invokeAndWait(() -> { });
		}
		return search().hits().stream().map(SearchHit::getName).collect(Collectors.toList());
	}

	/** Long enough that each of the two threads takes one: both are done with what came before. */
	private static Void pause() throws InterruptedException
	{
		TimeUnit.MILLISECONDS.sleep(50);
		return null;
	}

	/** RuneLite's item manager with these items in its price list (ids from 1000) and a client nobody may touch here. */
	private static ItemManager itemManager(String... names) throws Exception
	{
		Client client = proxy(Client.class, (p, m, a) ->
		{
			throw new AssertionError("must be called on client thread");
		});
		Constructor<?> c = ItemManager.class.getDeclaredConstructors()[0];
		c.setAccessible(true);
		Object[] args = Arrays.stream(c.getParameterTypes()).map(t -> t == Client.class ? client
			: t == ScheduledExecutorService.class ? proxy(ScheduledExecutorService.class, (p, m, a) -> null)
			: t == EventBus.class ? new EventBus() : null).toArray();
		ItemManager out = (ItemManager) c.newInstance(args);
		Map<Integer, ItemPrice> prices = new HashMap<>();
		for (String name : names)
		{
			ItemPrice p = new ItemPrice();
			p.setId(1000 + prices.size());
			p.setName(name);
			prices.put(p.getId(), p);
		}
		Field f = ItemManager.class.getDeclaredField("itemPrices");
		f.setAccessible(true);
		f.set(out, prices);
		return out;
	}

	private static <T> T proxy(Class<T> type, InvocationHandler handler)
	{
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
	}
}
