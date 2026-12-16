package com.flippingutilities.v2.ingame;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.model.PartialOffer;
import com.flippingutilities.ui.widgets.SlotActivityTimer;
import com.flippingutilities.utilities.Constants;
import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.live.SnapshotBuilder;
import com.flippingutilities.v2.live.V1LiveSnapshotAdapter;
import net.runelite.api.Client;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.ItemContainer;
import net.runelite.api.VarClientInt;
import net.runelite.api.VarClientStr;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.gameval.ItemID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStats;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Everything the live loop reads from the game client, and the one thing it writes. Every method runs on the client
 * thread and only reads varps/widgets or copies references, so each call is well under a millisecond (the history
 * copy on login is the exception: 1-3 ms on a 180k-offer profile, measured).
 *
 * <h3>Automation boundary</h3>
 * {@link #setPromptValue} is the only write. It types a number into the GE price/quantity prompt the user opened
 * themselves, and it is only ever called in direct response to the user's own key press or click on one of our
 * widgets (a chip, the price chart, the Re-price tag). It never presses Enter, never clicks, never opens a menu or
 * an interface, and never confirms an offer: the user still submits the prompt and clicks Confirm.
 */
public final class GeClient
{
	static final int GE_OFFER_INIT_STATE_CHILD_ID = 20;
	static final String PRICE_PROMPT = "Set a price for each item:";
	static final String BUY_QUANTITY_PROMPT = "How many do you wish to buy?";
	static final String SELL_QUANTITY_PROMPT = "How many do you wish to sell?";

	public enum Prompt
	{
		NONE, PRICE, QUANTITY
	}

	private GeClient()
	{
	}

	/** True while the GE "Set up offer" panel (or a prompt on top of it) is showing. */
	public static boolean setupOpen(Client client)
	{
		Widget setup = client.getWidget(InterfaceID.GeOffers.SETUP);
		return setup != null && !setup.isHidden();
	}

	/** Which GE numeric prompt is open over the offer setup, if any. */
	public static Prompt prompt(Client client)
	{
		int mode = client.getVarcIntValue(VarClientInt.INPUT_TYPE);
		if (mode != Constants.MESLAYER_MODE_INT_INPUT && mode != Constants.MESLAYER_MODE_LONG_INPUT)
		{
			return Prompt.NONE;
		}
		Widget text = client.getWidget(InterfaceID.Chatbox.MES_TEXT);
		if (text == null || text.isHidden() || client.getWidget(InterfaceID.GeOffers.SETUP_DESC) == null)
		{
			return Prompt.NONE;
		}
		return promptOf(mode, text.getText());
	}

	/**
	 * Prices use the long input mode since the 2026-09-30 game update, quantities the int mode; the prompt text is
	 * checked too so a client from before that update still works.
	 */
	static Prompt promptOf(int mode, String text)
	{
		if (PRICE_PROMPT.equals(text))
		{
			return Prompt.PRICE;
		}
		if (BUY_QUANTITY_PROMPT.equals(text) || SELL_QUANTITY_PROMPT.equals(text))
		{
			return Prompt.QUANTITY;
		}
		if (mode == Constants.MESLAYER_MODE_LONG_INPUT)
		{
			return Prompt.PRICE;
		}
		return mode == Constants.MESLAYER_MODE_INT_INPUT ? Prompt.QUANTITY : Prompt.NONE;
	}

	/**
	 * Types {@code value} into the open GE prompt. See the class comment: only call this from the user's own key
	 * press or click on our widget, while the prompt they opened is showing.
	 */
	public static boolean setPromptValue(Client client, long value)
	{
		Widget input = client.getWidget(InterfaceID.Chatbox.MES_TEXT2);
		if (input == null || prompt(client) == Prompt.NONE)
		{
			return false;
		}
		input.setText(value + "*");
		client.setVarcStrValue(VarClientStr.INPUT_TEXT, String.valueOf(value));
		return true;
	}

	/**
	 * The offer being set up, or null without one. {@code fallbackItemId} is used when the setup has no item yet
	 * (the sidebar editor previews values for the highlighted item).
	 */
	public static OfferContext offerContext(Client client, ItemManager items, int fallbackItemId, long nowMs)
	{
		int itemId = client.getVarpValue(VarPlayerID.TRADINGPOST_SEARCH);
		boolean inSetup = setupOpen(client) && itemId > 0;
		if (!inSetup)
		{
			itemId = fallbackItemId;
		}
		if (itemId <= 0)
		{
			return null;
		}
		boolean buy = true;
		Widget setup = client.getWidget(InterfaceID.GeOffers.SETUP);
		if (setup != null)
		{
			Widget state = setup.getChild(GE_OFFER_INIT_STATE_CHILD_ID);
			buy = state == null || !"Sell offer".equals(state.getText());
		}
		ItemStats stats = items.getItemStats(itemId);
		return OfferContext.builder()
			.itemId(itemId)
			.itemName(items.getItemComposition(itemId).getName())
			.buy(buy)
			.price(inSetup ? client.getVarpLongValue(Constants.GE_SETUP_PRICE_VARP) : 0)
			.quantity(inSetup ? client.getVarbitValue(VarbitID.GE_NEWOFFER_QUANTITY) : 0)
			.coins(coins(client))
			.geLimit(stats == null ? 0 : stats.getGeLimit())
			.nowMs(nowMs)
			.slot(client.getVarbitValue(VarbitID.GE_SELECTEDSLOT) - 1)
			.build();
	}

	public static long coins(Client client)
	{
		ItemContainer inv = client.getItemContainer(InventoryID.INV);
		return inv == null ? 0 : inv.count(ItemID.COINS);
	}

	/** The 8 slots as raw facts for the snapshot (no derived values). */
	public static List<SnapshotBuilder.SlotInput> slots(Client client, ItemManager items, AccountData account)
	{
		GrandExchangeOffer[] offers = client.getGrandExchangeOffers();
		List<SnapshotBuilder.SlotInput> out = new ArrayList<>(8);
		for (int i = 0; i < 8; i++)
		{
			GrandExchangeOffer o = offers == null || i >= offers.length ? null : offers[i];
			if (o == null || o.getState() == GrandExchangeOfferState.EMPTY || o.getItemId() <= 0)
			{
				out.add(null);
				continue;
			}
			GrandExchangeOfferState s = o.getState();
			boolean buy = s == GrandExchangeOfferState.BUYING || s == GrandExchangeOfferState.BOUGHT
				|| s == GrandExchangeOfferState.CANCELLED_BUY;
			boolean active = s == GrandExchangeOfferState.BUYING || s == GrandExchangeOfferState.SELLING;
			Long lastActivity = null;
			String tradeId = null;
			if (account != null)
			{
				List<SlotActivityTimer> timers = account.getSlotTimers();
				if (timers != null && i < timers.size())
				{
					Instant last = timers.get(i).getLastUpdate();
					lastActivity = last == null || timers.get(i).offerOccurredAtUnknownTime ? null : last.toEpochMilli();
				}
				tradeId = tradeIdOf(account, o.getItemId(), i, buy);
			}
			out.add(SnapshotBuilder.SlotInput.builder()
				.index(i)
				.itemId(o.getItemId())
				.itemName(items.getItemComposition(o.getItemId()).getName())
				.buy(buy)
				.phase(active ? SlotView.Phase.ACTIVE : SlotView.Phase.DONE)
				.listedPrice(o.getPrice())
				.filledQty(o.getQuantitySold())
				.totalQty(o.getTotalQuantity())
				.spent(o.getSpent())
				.lastActivityAt(lastActivity)
				.tradeId(tradeId)
				.build());
		}
		return out;
	}

	/** Id of the slot's trade in the history (the newest offer of that slot and side), or null. */
	static String tradeIdOf(AccountData account, int itemId, int slot, boolean buy)
	{
		FlippingItem item = findItem(account, itemId);
		if (item == null)
		{
			return null;
		}
		List<OfferEvent> offers = item.getHistory().getCompressedOfferEvents();
		for (int i = offers.size() - 1, seen = 0; i >= 0 && seen < 50; i--, seen++)
		{
			OfferEvent o = offers.get(i);
			if (o.getSlot() == slot && o.isBuy() == buy)
			{
				return o.getUuid();
			}
		}
		return null;
	}

	static FlippingItem findItem(AccountData account, int itemId)
	{
		for (FlippingItem item : account.getTrades())
		{
			if (item.getItemId() == itemId)
			{
				return item;
			}
		}
		return null;
	}

	/** GE limit usage of every item the account bought in its current limit window. */
	public static Map<Integer, LimitInfo> limits(AccountData account, long nowMs)
	{
		if (account == null)
		{
			return Collections.emptyMap();
		}
		Map<Integer, LimitInfo> out = new HashMap<>();
		for (FlippingItem item : account.getTrades())
		{
			Instant reset = item.getGeLimitResetTime();
			if (reset == null || reset.toEpochMilli() <= nowMs)
			{
				continue;
			}
			int used = item.getItemsBoughtThisLimitWindow();
			if (used > 0)
			{
				out.put(item.getItemId(), new LimitInfo(item.getItemId(), item.getTotalGELimit(), used, reset.toEpochMilli()));
			}
		}
		return out;
	}

	/**
	 * One item's history, copied so the ledger thread never iterates a list the client thread appends to.
	 *
	 * @param partials recipe-consumed parts for that item (offer uuid to partial offer)
	 */
	public static V1LiveSnapshotAdapter.ItemHistory history(String accountName, FlippingItem item,
														   Map<String, PartialOffer> partials)
	{
		return new V1LiveSnapshotAdapter.ItemHistory(accountName, item.getItemId(), item.getItemName(),
			new ArrayList<>(item.getHistory().getCompressedOfferEvents()),
			partials == null || partials.isEmpty() ? Collections.emptyMap() : new HashMap<>(partials));
	}

	/** Every item of every account, for a full rebuild (login, data reload). */
	public static List<V1LiveSnapshotAdapter.ItemHistory> histories(Map<String, AccountData> accounts,
																	Function<AccountData, Function<Integer, Map<String, PartialOffer>>> partialsOf)
	{
		List<V1LiveSnapshotAdapter.ItemHistory> out = new ArrayList<>();
		accounts.forEach((name, account) -> {
			if (account == null)
			{
				return;
			}
			Function<Integer, Map<String, PartialOffer>> partials = partialsOf.apply(account);
			for (FlippingItem item : account.getTrades())
			{
				out.add(history(name, item, partials.apply(item.getItemId())));
			}
		});
		return out;
	}
}
