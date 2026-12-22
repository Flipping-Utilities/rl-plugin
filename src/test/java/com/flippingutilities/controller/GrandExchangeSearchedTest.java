package com.flippingutilities.controller;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.v2.storage.StarStore;
import net.runelite.api.Client;
import net.runelite.api.events.GrandExchangeSearched;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class GrandExchangeSearchedTest {
    @Test
    public void untrackedAccountsKeepTheRegularSearch() throws Exception {
        FlippingPlugin plugin = plugin("1", new AtomicReference<>());
        // ironmen and seasonal worlds are not tracked, so no account is logged in
        set(plugin, "currentlyLoggedInAccount", null);
        GrandExchangeSearched event = new GrandExchangeSearched();
        plugin.onGrandExchangeSearched(event);
        assertFalse(event.isConsumed());
    }

    @Test
    public void accountWithoutDataKeepsTheRegularSearch() throws Exception {
        FlippingPlugin plugin = plugin("1", new AtomicReference<>());
        set(plugin, "currentlyLoggedInAccount", "Unknown account");
        GrandExchangeSearched event = new GrandExchangeSearched();
        plugin.onGrandExchangeSearched(event);
        assertFalse(event.isConsumed());
    }

    @Test
    public void quickSearchCodeListsTheFavorites() throws Exception {
        AtomicReference<short[]> results = new AtomicReference<>();
        FlippingPlugin plugin = plugin("1", results);
        set(plugin, "currentlyLoggedInAccount", "Main");
        GrandExchangeSearched event = new GrandExchangeSearched();
        plugin.onGrandExchangeSearched(event);
        assertTrue(event.isConsumed());
        assertArrayEquals(new short[]{4151}, results.get());
    }

    /** 2.0's own stars: the 1.x copy lacks what was starred since the upgrade, and may not be loaded at all. */
    @Test
    public void quickSearchCodeListsTheStarsOf20() throws Exception {
        AtomicReference<short[]> results = new AtomicReference<>();
        FlippingPlugin plugin = plugin("7", results);
        set(plugin, "currentlyLoggedInAccount", "No 1.x copy");
        StarStore store = new StarStore(net.runelite.client.util.Filepath.Unchecked.getRooted(folder.getRoot().toPath()));
        store.set(Collections.singletonList("111"), 561, id -> new StarStore.Star("Nature rune", "7"), id -> Collections.emptyMap());
        store.set(Collections.singletonList("111"), 562, id -> new StarStore.Star("Chaos rune", "8"), id -> Collections.emptyMap());
        V2Integration v2 = new V2Integration(plugin);
        set(v2.stars(), "store", store);
        set(plugin, "v2", v2);
        GrandExchangeSearched event = new GrandExchangeSearched();
        plugin.onGrandExchangeSearched(event);
        assertTrue(event.isConsumed());
        assertArrayEquals(new short[]{561}, results.get());
    }

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static FlippingPlugin plugin(String input, AtomicReference<short[]> results) throws Exception {
        FlippingPlugin plugin = new FlippingPlugin();
        Client client = (Client) Proxy.newProxyInstance(Client.class.getClassLoader(), new Class[]{Client.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "getVarcStrValue":
                        return input;
                    case "getAccountHash":
                        return 111L;
                    case "setGeSearchResultIds":
                        results.set((short[]) args[0]);
                        return null;
                    default:
                        return null;
                }
            });
        set(plugin, "client", client);
        DataHandler dataHandler = new DataHandler(plugin);
        AccountData main = new AccountData();
        FlippingItem whip = new FlippingItem(4151, "Abyssal whip", 70, "Main");
        whip.setFavorite(true);
        whip.setFavoriteCode("1");
        main.getTrades().add(whip);
        Map<String, AccountData> accounts = new HashMap<>();
        accounts.put("Main", main);
        set(dataHandler, "accountSpecificData", accounts);
        set(plugin, "dataHandler", dataHandler);
        return plugin;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
