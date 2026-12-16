package com.flippingutilities.model;

import org.junit.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class AccountDataItemsTest
{
    @Test
    public void recognisesMembersPlaceholderNames()
    {
        assertTrue(AccountData.isPlaceholderItemName("Members object"));
        assertTrue(AccountData.isPlaceholderItemName("Dual macuahuitl (Members)"));
        assertTrue(AccountData.isPlaceholderItemName(""));
        assertTrue(AccountData.isPlaceholderItemName(null));
        assertFalse(AccountData.isPlaceholderItemName("Dual macuahuitl"));
        assertFalse(AccountData.isPlaceholderItemName("Members' cape"));
    }

    @Test
    public void mergesDuplicateItemsIntoOne()
    {
        FlippingItem real = item(28997, "Dual macuahuitl", offer("a", "2026-12-01T00:00:00Z"), offer("b", "2026-12-02T00:00:00Z"));
        FlippingItem placeholder = item(28997, "Dual macuahuitl (Members)", offer("c", "2026-12-05T00:00:00Z"));
        FlippingItem other = item(4151, "Abyssal whip", offer("d", "2026-12-03T00:00:00Z"));
        placeholder.setValidFlippingPanelItem(false);

        AccountData account = new AccountData();
        account.getTrades().addAll(Arrays.asList(real, other, placeholder));

        assertEquals(1, account.mergeDuplicateItems());

        List<FlippingItem> trades = account.getTrades();
        assertEquals(2, trades.size());
        assertEquals(28997, trades.get(0).getItemId());
        assertEquals(4151, trades.get(1).getItemId());

        FlippingItem merged = trades.get(0);
        // the placeholder item was the latest active one, but the real name wins
        assertEquals("Dual macuahuitl", merged.getItemName());
        assertEquals(3, merged.getHistory().getCompressedOfferEvents().size());
        assertTrue(merged.getValidFlippingPanelItem());
        assertEquals(Instant.parse("2026-12-05T00:00:00Z"), merged.getLatestActivityTime());
    }

    @Test
    public void mergeDropsOffersPresentInBothDuplicates()
    {
        OfferEvent shared = offer("a", "2026-12-01T00:00:00Z");
        FlippingItem first = item(28997, "Dual macuahuitl", shared);
        FlippingItem second = item(28997, "Dual macuahuitl", shared.clone(), offer("b", "2026-12-02T00:00:00Z"));

        AccountData account = new AccountData();
        account.getTrades().addAll(Arrays.asList(first, second));

        assertEquals(1, account.mergeDuplicateItems());
        assertEquals(1, account.getTrades().size());
        assertEquals(2, account.getTrades().get(0).getHistory().getCompressedOfferEvents().size());
    }

    @Test
    public void leavesTradesAloneWithoutDuplicates()
    {
        FlippingItem whip = item(4151, "Abyssal whip", offer("a", "2026-12-01T00:00:00Z"));
        AccountData account = new AccountData();
        account.getTrades().add(whip);

        assertEquals(0, account.mergeDuplicateItems());
        assertSame(whip, account.getTrades().get(0));
    }

    @Test
    public void findOrAddItemOnlyAddsOncePerIdAcrossThreads() throws Exception
    {
        AccountData account = new AccountData();
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        for (int i = 0; i < threads; i++)
        {
            pool.submit(() -> {
                start.await();
                for (int id = 0; id < 500; id++)
                {
                    int itemId = id;
                    account.findOrAddItem(itemId, () -> new FlippingItem(itemId, "item " + itemId, 0, "a"));
                }
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));

        assertEquals(500, account.getTrades().size());
    }

    private static FlippingItem item(int itemId, String name, OfferEvent... offers)
    {
        FlippingItem item = new FlippingItem(itemId, name, 0, "account");
        item.getHistory().getCompressedOfferEvents().addAll(Arrays.asList(offers));
        item.hydrate(0);
        return item;
    }

    private static OfferEvent offer(String uuid, String time)
    {
        OfferEvent offer = new OfferEvent();
        offer.setUuid(uuid);
        offer.setTime(Instant.parse(time));
        offer.setBuy(true);
        offer.setCurrentQuantityInTrade(1);
        offer.setPrice(100);
        return offer;
    }
}
