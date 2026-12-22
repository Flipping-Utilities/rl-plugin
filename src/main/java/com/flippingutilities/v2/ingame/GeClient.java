package com.flippingutilities.v2.ingame;

import com.flippingutilities.utilities.Constants;
import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.live.SnapshotBuilder;
import com.flippingutilities.v2.live.GeEvent;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.live.LimitWindow;
import com.flippingutilities.v2.live.TrackedSlot;
import net.runelite.api.Client;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.ItemContainer;
import net.runelite.api.gameval.VarClientID;

import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.gameval.ItemID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStats;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntUnaryOperator;

/**
 * Everything the live loop reads from the game client, and the one thing it writes. Every method runs on the client
 * thread and only reads varps/widgets or copies references, so each call is well under a millisecond.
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
		int mode = client.getVarcIntValue(VarClientID.MESLAYERMODE);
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
		return setPromptValue(client, value, null);
	}

	/**
	 * As {@link #setPromptValue(Client, long)}, only when the open prompt is of the {@code expected} kind (null: any
	 * GE price/quantity prompt), so a price queued for the price prompt can't be typed into the quantity one.
	 */
	public static boolean setPromptValue(Client client, long value, Prompt expected)
	{
		Widget input = client.getWidget(InterfaceID.Chatbox.MES_TEXT2);
		Prompt open = input == null ? Prompt.NONE : prompt(client);
		if (open == Prompt.NONE || (expected != null && open != expected))
		{
			return false;
		}
		input.setText(value + "*");
		client.setVarcStrValue(VarClientID.MESLAYERINPUT, String.valueOf(value));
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
			.price(inSetup ? client.getVarpLongValue(VarPlayerID.GE_NEWOFFER_PRICE) : 0)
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

	/**
	 * The 8 slots as raw facts for the snapshot (no derived values): the client's offers, with the trade id and the
	 * last fill time of the tracker's order where that order is the one in the slot.
	 */
	public static List<SnapshotBuilder.SlotInput> slots(Client client, ItemManager items, GeOfferTracker tracker)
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
			GeEvent e = GeEvent.of(i, o, -1);
			out.add(slotInput(e, items.getItemComposition(o.getItemId()).getName(), tracker == null ? null : tracker.slot(i)));
		}
		return out;
	}

	/**
	 * One slot's facts. The tracked order gives its id and last activity only when it is the order in the slot (same
	 * item, side, size and listed price, fills never behind): otherwise the tracker hasn't seen this order's events yet.
	 */
	static SnapshotBuilder.SlotInput slotInput(GeEvent e, String itemName, TrackedSlot t)
	{
		boolean same = t != null && t.getItemId() == e.getItemId() && t.isBuy() == e.isBuy()
			&& t.getTotalQty() == e.getTotalQty() && t.getFilledQty() <= e.getFilledQty() && t.samePrice(e.getListedPrice());
		return SnapshotBuilder.SlotInput.builder()
			.index(e.getSlot())
			.itemId(e.getItemId())
			.itemName(itemName)
			.buy(e.isBuy())
			.phase(e.isActive() ? SlotView.Phase.ACTIVE : SlotView.Phase.DONE)
			.listedPrice(e.getListedPrice())
			.filledQty(e.getFilledQty())
			.totalQty(e.getTotalQty())
			.spent(e.getSpent())
			.lastActivityAt(same ? t.getLastActivityAt() : null)
			.tradeId(same ? t.getId() : null)
			.build();
	}

	/** GE limit usage of every item bought in a limit window still running ({@link GeOfferTracker#limits}). */
	public static Map<Integer, LimitInfo> limits(Map<Integer, LimitWindow> windows, IntUnaryOperator geLimit)
	{
		Map<Integer, LimitInfo> out = new HashMap<>();
		for (Map.Entry<Integer, LimitWindow> e : windows.entrySet())
		{
			LimitWindow w = e.getValue();
			if (w.getUsed() > 0)
			{
				out.put(e.getKey(), new LimitInfo(e.getKey(), geLimit.applyAsInt(e.getKey()),
					(int) Math.min(Integer.MAX_VALUE, w.getUsed()), w.getResetAt()));
			}
		}
		return out;
	}

	/** The item's GE buy limit, or 0 when unknown (client thread: item stats are cached by the client). */
	public static int geLimit(ItemManager items, int itemId)
	{
		ItemStats s = items.getItemStats(itemId);
		return s == null ? 0 : s.getGeLimit();
	}
}
