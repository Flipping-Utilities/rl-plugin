package com.flippingutilities.db;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.utilities.Constants;
import com.google.gson.Gson;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.Assert.assertEquals;

public class LongPricePersistenceTest {
    private static final String ACCOUNT = "Long prices";
    private static final long BUY_PRICE = 3_000_000_001L;
    private static final long SELL_PRICE = 5_000_000_001L;
    private static final Instant TIME = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    public void jsonKeepsLongPrices() {
        Gson gson = new Gson();
        assertMoney(gson.fromJson(gson.toJson(account()), AccountData.class));
    }

    @Test
    public void theTaxDoesNotNarrowToInt() {
        OfferEvent oldTax = offer(false, SELL_PRICE, 1000);
        oldTax.setTime(Instant.ofEpochSecond(Constants.GE_TAX_START + 1));
        assertEquals(SELL_PRICE - Constants.GE_TAX_CAP, oldTax.getPrice());
        assertEquals(Constants.GE_TAX_CAP, oldTax.getTaxPaidPerItem());
    }

    private AccountData account() {
        OfferEvent buy = offer(true, BUY_PRICE, 3);
        OfferEvent sell = offer(false, SELL_PRICE, 3);
        sell.setTime(TIME.plusSeconds(60));
        FlippingItem item = new FlippingItem(4151, "Abyssal whip", 70, ACCOUNT);
        item.setValidFlippingPanelItem(true);
        item.getHistory().setCompressedOfferEvents(Arrays.asList(buy, sell));
        AccountData account = new AccountData();
        account.setTrades(Collections.singletonList(item));
        return account;
    }

    private List<OfferEvent> offers(AccountData account) {
        return account.getTrades().get(0).getHistory().getCompressedOfferEvents();
    }

    private void assertMoney(AccountData account) {
        List<OfferEvent> offers = offers(account);
        assertEquals(BUY_PRICE, offers.get(0).getPreTaxPrice());
        assertEquals(SELL_PRICE, offers.get(1).getPreTaxPrice());
        assertEquals(5_000_000L, offers.get(1).getTaxPaidPerItem());
    }

    private OfferEvent offer(boolean buy, long price, int quantity) {
        return new OfferEvent(UUID.randomUUID().toString(), buy, 4151, quantity, price, TIME,
            2, buy ? GrandExchangeOfferState.BOUGHT : GrandExchangeOfferState.SOLD,
            10, 10, quantity, null, false, ACCOUNT, null, price, price * quantity, null);
    }
}
