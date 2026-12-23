package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.storage.JournalLines;

/**
 * Fill lines as columns: {@link #write} and {@link In} mirror each other. A fill is journaled right after its trade line
 * and completes it, so nearly every number is what {@link Facts} expects.
 */
final class FillColumns
{
	private static final int BUY = 1, EXTRA = 1 << 1, ACCOUNT = 1 << 2, ARRIVAL = 1 << 3, REMOTE = 1 << 4;

	private final GroupOut g;

	FillColumns(GroupOut g)
	{
		this.g = g;
	}

	/** Fills with a value version 1 doesn't have stay text. */
	static boolean fits(FillRecord f)
	{
		return ColumnValues.holdsExtra(f.getExtra()) && ColumnValues.holds(ColumnValues.QUALITIES, f.getQuality());
	}

	void write(FillRecord f, long arrivedAt, boolean remote)
	{
		boolean arrival = arrivedAt != f.getAtMax();
		g.at(Column.FILL_FLAGS).count((f.isBuy() ? BUY : 0) | (f.getExtra() != null ? EXTRA : 0) | (f.getAccount() != null ? ACCOUNT : 0)
			| (arrival ? ARRIVAL : 0) | (remote ? REMOTE : 0));
		int id = g.id(Column.FILL_ID, f.getTradeId());
		Facts x = g.facts;
		g.at(Column.FILL_SEQ).num((long) f.getSeq() - x.fillCount[id]);
		g.at(Column.FILL_ITEM).num((long) f.getItemId() - x.tradeItem[id]);
		g.at(Column.FILL_QTY).num(f.getQty() - (x.tradeFilled[id] - x.fillUnits[id]));
		g.at(Column.FILL_SPENT).num(f.getSpent() - (x.tradeSpent[id] - x.fillSpent[id]));
		g.at(Column.FILL_FROM).num(f.getAtMin() - x.expectedFrom(id));
		g.at(Column.FILL_TO).num(f.getAtMax() - x.tradeUpdated[id]);
		if (arrival)
		{
			g.at(Column.FILL_ARRIVAL).num(arrivedAt - x.tradeArrival[id]);
		}
		g.text(Column.FILL_TEXT, f.getQuality().wire());
		if (f.getExtra() != null)
		{
			g.text(Column.FILL_TEXT, f.getExtra());
		}
		if (f.getAccount() != null)
		{
			g.text(Column.FILL_TEXT, f.getAccount());
		}
		x.fill(id, f.getSeq(), f.getItemId(), f.isBuy(), f.getQty(), f.getSpent(), f.getAtMin(), f.getAtMax(), arrivedAt);
	}

	/** Reads the fill rows in order. */
	static final class In
	{
		private final GroupIn g;
		private final boolean records;
		private final Facts facts;
		private final ColumnIn flags;
		private final ColumnIn ids;
		private final ColumnIn seqs;
		private final ColumnIn items;
		private final ColumnIn qtys;
		private final ColumnIn spents;
		private final ColumnIn froms;
		private final ColumnIn tos;
		private final ColumnIn arrivals;
		private final LateColumn texts;

		/** @param records whether records are asked for: otherwise only what later rows depend on is read */
		In(GroupIn g, boolean records)
		{
			this.g = g;
			this.records = records;
			this.facts = g.facts();
			this.flags = g.at(Column.FILL_FLAGS);
			this.ids = g.at(Column.FILL_ID);
			this.seqs = g.at(Column.FILL_SEQ);
			this.items = g.at(Column.FILL_ITEM);
			this.qtys = g.at(Column.FILL_QTY);
			this.spents = g.at(Column.FILL_SPENT);
			this.froms = g.at(Column.FILL_FROM);
			this.tos = g.at(Column.FILL_TO);
			this.arrivals = g.at(Column.FILL_ARRIVAL);
			this.texts = new LateColumn(g, Column.FILL_TEXT);
		}

		/** The next row; null when the filter doesn't want its item, or anything here ({@code reached} false). */
		JournalLines.Decoded next(RowFilter filter, boolean reached)
		{
			int f = flags.size();
			int id = g.ids().use(ids);
			int seq = (int) (seqs.num() + facts.fillCount[id]);
			int item = (int) (items.num() + facts.tradeItem[id]);
			long qty = qtys.num() + (facts.tradeFilled[id] - facts.fillUnits[id]);
			long spent = spents.num() + (facts.tradeSpent[id] - facts.fillSpent[id]);
			long from = froms.num() + facts.expectedFrom(id);
			long to = tos.num() + facts.tradeUpdated[id];
			long arrivedAt = (f & ARRIVAL) != 0 ? arrivals.num() + facts.tradeArrival[id] : to;
			boolean buy = (f & BUY) != 0;
			facts.fill(id, seq, item, buy, qty, spent, from, to, arrivedAt);
			if (!records)
			{
				return null;
			}
			if (!reached || !filter.wants(item))
			{
				texts.pass(1 + (f / EXTRA & 1) + (f / ACCOUNT & 1));
				return null;
			}
			FillRecord r = FillRecord.builder().tradeId(g.ids().text(id)).seq(seq).itemId(item).buy(buy).qty(qty).spent(spent)
				.atMin(from).atMax(to).quality(g.en(texts.size(), Quality::fromWire)).extra((f & EXTRA) != 0 ? texts.text() : null)
				.account((f & ACCOUNT) != 0 ? texts.text() : null).build();
			return g.known(new JournalLines.Decoded(r, arrivedAt, new int[]{item}, (f & REMOTE) != 0));
		}
	}
}
