package com.flippingutilities.v2.live;

import lombok.Getter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The immutable view model every live surface reads (slot overlay, offer chips, chat lines, HUD, chart lines, and
 * later the sidebar). A new instance is published atomically after each offer event or wiki price tick; readers grab
 * the current one and only do O(1) lookups, so the same item shows the same numbers everywhere.
 * <p>
 * Built off the client thread by a {@link LiveSnapshotProvider}; never mutated after construction.
 */
@Getter
public final class LiveSnapshot
{
	public static final LiveSnapshot EMPTY = new LiveSnapshot(0, 0, null, Collections.emptyMap(), emptySlots(),
		SessionTotals.EMPTY, Collections.emptyMap(), Collections.emptyMap(), Collections.emptyList());

	/** Increases with every published snapshot. */
	private final long generation;
	private final long computedAtMs;
	/** Account the slots, session and limits belong to (the logged-in one), or null when logged out. */
	private final String accountId;
	/** accountId -> itemId -> position. Contains every item ever traded, held or not. */
	private final Map<String, Map<Integer, Position>> positions;
	/** Always 8 entries. */
	private final List<SlotView> slots;
	private final SessionTotals session;
	/** itemId -> limit state, for the logged-in account. */
	private final Map<Integer, LimitInfo> limits;
	/** itemId -> wiki prices. */
	private final Map<Integer, MarketPrices> market;
	/** Finished sales of the logged-in account closed during the session, oldest first. */
	private final List<SaleResult> sessionSales;
	/** Buys of the logged-in account the numbers above don't have yet. */
	private final BuysOnTheWay buysOnTheWay;

	public LiveSnapshot(long generation, long computedAtMs, String accountId, Map<String, Map<Integer, Position>> positions,
						List<SlotView> slots, SessionTotals session, Map<Integer, LimitInfo> limits,
						Map<Integer, MarketPrices> market, List<SaleResult> sessionSales)
	{
		this(generation, computedAtMs, accountId, positions, slots, session, limits, market, sessionSales, BuysOnTheWay.NONE);
	}

	public LiveSnapshot(long generation, long computedAtMs, String accountId, Map<String, Map<Integer, Position>> positions,
						List<SlotView> slots, SessionTotals session, Map<Integer, LimitInfo> limits,
						Map<Integer, MarketPrices> market, List<SaleResult> sessionSales, BuysOnTheWay buysOnTheWay)
	{
		this.generation = generation;
		this.computedAtMs = computedAtMs;
		this.accountId = accountId;
		this.positions = positions;
		this.slots = slots;
		this.session = session;
		this.limits = limits;
		this.market = market;
		this.sessionSales = sessionSales;
		this.buysOnTheWay = buysOnTheWay;
	}

	/** The logged-in account's position in an item, or null when it never traded it. */
	public Position position(int itemId)
	{
		return accountId == null ? null : position(accountId, itemId);
	}

	public Position position(String account, int itemId)
	{
		Map<Integer, Position> byItem = positions.get(account);
		return byItem == null ? null : byItem.get(itemId);
	}

	public SlotView slot(int index)
	{
		return index >= 0 && index < slots.size() ? slots.get(index) : SlotView.empty(index);
	}

	public LimitInfo limit(int itemId)
	{
		return limits.get(itemId);
	}

	public MarketPrices market(int itemId)
	{
		return market.get(itemId);
	}

	static List<SlotView> emptySlots()
	{
		List<SlotView> slots = new ArrayList<>(8);
		for (int i = 0; i < 8; i++)
		{
			slots.add(SlotView.empty(i));
		}
		return Collections.unmodifiableList(slots);
	}
}
