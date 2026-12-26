package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.JournalLines;

/** Trade lines as columns: {@link #write} and {@link In} mirror each other, field by field. */
final class TradeColumns
{
	private static final int BUY = 1, SLOT = 1 << 1, PRICE = 1 << 2, TICKS = 1 << 3, SOURCE = 1 << 4, EXCLUDED = 1 << 5,
		DELETED = 1 << 6, EXTRA = 1 << 7, ACCOUNT = 1 << 8, ARRIVAL = 1 << 9, REMOTE = 1 << 10;

	private final GroupOut g;
	private long lastUpdated;

	TradeColumns(GroupOut g)
	{
		this.g = g;
	}

	/** Trades with a rare field, or a value version 1 doesn't have, stay text. */
	static boolean fits(TradeRecord t)
	{
		return t.getNote() == null && t.getPool() == null && t.getModifiedAt() == null && t.getSameAs() == null
			&& ColumnValues.holdsExtra(t.getExtra())
			&& ColumnValues.holds(ColumnValues.TRADE_STATES, t.getState());
	}

	void write(TradeRecord t, long arrivedAt, boolean remote)
	{
		boolean arrival = arrivedAt != t.getUpdatedAt();
		g.at(Column.TRADE_FLAGS).count((t.isBuy() ? BUY : 0) | (t.getSlot() != null ? SLOT : 0) | (t.getOfferPrice() != null ? PRICE : 0)
			| (t.getTicksToFirstFill() != null ? TICKS : 0) | (t.getSource() != null ? SOURCE : 0) | (t.isExcluded() ? EXCLUDED : 0)
			| (t.isDeleted() ? DELETED : 0) | (t.getExtra() != null ? EXTRA : 0) | (t.getAccount() != null ? ACCOUNT : 0)
			| (arrival ? ARRIVAL : 0) | (remote ? REMOTE : 0));
		int id = g.id(Column.TRADE_ID, t.getId());
		Facts facts = g.facts;
		boolean known = facts.tradeKnown[id]; // another line of the same order
		long filled = t.getFilledQty();
		g.at(Column.TRADE_ITEM).num(known ? (long) t.getItemId() - facts.tradeItem[id] : t.getItemId());
		g.at(Column.TRADE_FILLED).num(filled);
		writeSpent(g.at(Column.TRADE_SPENT), t.getSpent(), filled);
		g.at(Column.TRADE_UPDATED).num(t.getUpdatedAt() - lastUpdated);
		lastUpdated = t.getUpdatedAt();
		g.at(Column.TRADE_CREATED).num(known ? t.getCreatedAt() - facts.tradeCreated[id] : t.getUpdatedAt() - t.getCreatedAt());
		if (arrival)
		{
			g.at(Column.TRADE_ARRIVAL).num(arrivedAt - t.getUpdatedAt());
		}
		facts.trade(id, t.getItemId(), filled, t.getSpent(), t.getCreatedAt(), t.getUpdatedAt(), arrivedAt);

		g.at(Column.TRADE_TOTAL).num(t.getTotalQty() - filled);
		if (t.getOfferPrice() != null)
		{
			g.at(Column.TRADE_PRICE).num(t.getOfferPrice() - (filled > 0 ? t.getSpent() / filled : 0));
		}
		if (t.getSlot() != null)
		{
			g.at(Column.TRADE_SLOT).num(t.getSlot());
		}
		g.text(Column.TRADE_STATE, t.getState().wire());
		if (t.getTicksToFirstFill() != null)
		{
			g.at(Column.TRADE_TICKS).num(t.getTicksToFirstFill());
		}
		if (t.getSource() != null)
		{
			g.text(Column.TRADE_TEXT, t.getSource());
		}
		if (t.getExtra() != null)
		{
			g.text(Column.TRADE_TEXT, t.getExtra());
		}
		if (t.getAccount() != null)
		{
			g.text(Column.TRADE_TEXT, t.getAccount());
		}
	}

	/** A total as its unit price and what is left over: prices come back, totals don't. */
	private static void writeSpent(ColumnOut c, long spent, long filled)
	{
		if (filled <= 0)
		{
			c.num(spent);
			return;
		}
		c.num(spent / filled);
		if (filled > 1)
		{
			c.num(spent % filled);
		}
	}

	private static long readSpent(ColumnIn c, long filled)
	{
		long v = c.num();
		return filled <= 1 ? v : v * filled + c.num();
	}

	/** Reads the trade rows in order. */
	static final class In
	{
		private final GroupIn g;
		/** Whether records are asked for: otherwise only what later rows depend on is read. */
		private final boolean records;
		private final Facts facts;
		private final ColumnIn flags;
		private final ColumnIn ids;
		private final ColumnIn items;
		private final ColumnIn filledQty;
		private final ColumnIn spentGp;
		private final ColumnIn updated;
		private final ColumnIn created;
		private final ColumnIn arrivals;
		private final LateColumn totals;
		private final LateColumn prices;
		private final LateColumn slots;
		private final LateColumn states;
		private final LateColumn ticks;
		private final LateColumn texts;
		private long lastUpdated;

		In(GroupIn g, boolean records)
		{
			this.g = g;
			this.records = records;
			this.facts = g.facts();
			this.flags = g.at(Column.TRADE_FLAGS);
			this.ids = g.at(Column.TRADE_ID);
			this.items = g.at(Column.TRADE_ITEM);
			this.filledQty = g.at(Column.TRADE_FILLED);
			this.spentGp = g.at(Column.TRADE_SPENT);
			this.updated = g.at(Column.TRADE_UPDATED);
			this.created = g.at(Column.TRADE_CREATED);
			this.arrivals = g.at(Column.TRADE_ARRIVAL);
			this.totals = new LateColumn(g, Column.TRADE_TOTAL);
			this.prices = new LateColumn(g, Column.TRADE_PRICE);
			this.slots = new LateColumn(g, Column.TRADE_SLOT);
			this.states = new LateColumn(g, Column.TRADE_STATE);
			this.ticks = new LateColumn(g, Column.TRADE_TICKS);
			this.texts = new LateColumn(g, Column.TRADE_TEXT);
		}

		/** The next row; null when the filter doesn't want its item, or anything here ({@code reached} false). */
		JournalLines.Decoded next(RowFilter filter, boolean reached)
		{
			int f = flags.size();
			int id = g.ids().use(ids);
			int item = (int) items.num();
			long filled = filledQty.num();
			long spent = readSpent(spentGp, filled);
			lastUpdated += updated.num();
			long createdAt = created.num();
			if (facts.tradeKnown[id])
			{
				item += facts.tradeItem[id];
				createdAt += facts.tradeCreated[id];
			}
			else
			{
				createdAt = lastUpdated - createdAt;
			}
			long arrivedAt = (f & ARRIVAL) != 0 ? lastUpdated + arrivals.num() : lastUpdated;
			facts.trade(id, item, filled, spent, createdAt, lastUpdated, arrivedAt);
			if (!records)
			{
				return null;
			}
			if (!reached || !filter.wants(item))
			{
				totals.pass(1);
				prices.pass(f / PRICE & 1);
				slots.pass(f / SLOT & 1);
				states.pass(1);
				ticks.pass(f / TICKS & 1);
				texts.pass((f / SOURCE & 1) + (f / EXTRA & 1) + (f / ACCOUNT & 1));
				return null;
			}
			TradeRecord t = TradeRecord.builder().id(g.ids().text(id)).itemId(item).buy((f & BUY) != 0).totalQty(totals.num() + filled)
				.offerPrice((f & PRICE) != 0 ? prices.num() + (filled > 0 ? spent / filled : 0) : null)
				.slot((f & SLOT) != 0 ? (int) slots.num() : null).filledQty(filled).spent(spent)
				.state(g.en(states.size(), TradeState::fromWire)).createdAt(createdAt).updatedAt(lastUpdated)
				.ticksToFirstFill((f & TICKS) != 0 ? (int) ticks.num() : null)
				.source((f & SOURCE) != 0 ? texts.text() : null).extra((f & EXTRA) != 0 ? texts.text() : null)
				.account((f & ACCOUNT) != 0 ? texts.text() : null)
				.excluded((f & EXCLUDED) != 0).deleted((f & DELETED) != 0).build();
			return g.known(new JournalLines.Decoded(t, arrivedAt, new int[]{item}, (f & REMOTE) != 0));
		}
	}
}
