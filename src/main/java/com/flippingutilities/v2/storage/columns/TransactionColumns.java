package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.TxState;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.storage.JournalLines;
import java.util.List;

/**
 * Transaction lines as columns: {@link #write} and {@link In} mirror each other. A transaction's money, times and item
 * follow from the fills its legs name, when those are in the same row group ({@link Legs}).
 */
final class TransactionColumns
{
	private static final int ACCOUNT = 1, STATE = 1 << 1, POOL = 1 << 2, COST = 1 << 3, PROCEEDS = 1 << 4, PROFIT = 1 << 5,
		OPENED = 1 << 6, WRITEOFF = 1 << 7, REASON = 1 << 8, PROVENANCE = 1 << 9, SUPERSEDES = 1 << 10, CREATED = 1 << 11,
		ARRIVAL = 1 << 12, REMOTE = 1 << 13, ITEMS = 1 << 14, UNTAGGED = 1 << 15, DECISION = 1 << 16;
	/** Flags with one value each in {@link Column#TX_TEXT}, besides the type and the method. */
	private static final int TEXTS = ACCOUNT | STATE | POOL | WRITEOFF | REASON | PROVENANCE;
	private static final String FILL_REF = "f:";
	private static final String DECIDED = "decision:";

	private final GroupOut g;
	private final Legs legs;
	private long lastClosed;
	private long lastCreated;

	TransactionColumns(GroupOut g)
	{
		this.g = g;
		this.legs = new Legs(g.facts);
	}

	/** Transactions with a recipe tree, a rare field or a value version 1 doesn't have stay text. */
	static boolean fits(TransactionRecord x)
	{
		return x.getTree() == null && x.getMakes().isEmpty() && x.getGroup() == null && x.getProducedMode() == null
			&& x.getUnitValue() == null && x.getNote() == null && x.getExtra() == null
			&& ColumnValues.holds(ColumnValues.TX_KINDS, x.getType()) && ColumnValues.holds(ColumnValues.TX_STATES, x.getState())
			&& ColumnValues.holds(ColumnValues.METHODS, x.getMethod()) && ColumnValues.holds(ColumnValues.POOLS, x.getPool())
			&& ColumnValues.holds(ColumnValues.WRITEOFFS, x.getWriteoffMode());
	}

	private static long zero(Long v)
	{
		return v == null ? 0 : v;
	}

	private static long profit(long proceeds, long tax, long cost, long otherCost, long retained)
	{
		return proceeds - tax - cost - otherCost + retained;
	}

	/** @param untagged the line doesn't name its items ({@code items} is what the store found) */
	void write(TransactionRecord x, long arrivedAt, int[] items, boolean untagged, boolean remote)
	{
		// new ids are numbered in this order, which the reader follows: the transaction's, its legs', its links'
		g.id(Column.TX_ID, x.getId());
		writeLegs(x.getInputs(), x.getOutputs());
		String decision = x.getProvenance() != null && x.getProvenance().startsWith(DECIDED)
			? x.getProvenance().substring(DECIDED.length()) : null;
		if (decision != null)
		{
			g.id(Column.TX_LINK, decision);
		}
		if (x.getSupersedes() != null)
		{
			g.id(Column.TX_LINK, x.getSupersedes());
		}
		int item = legs.item();
		boolean usualItem = items.length == 1 && items[0] == item;
		long natural = JournalLines.naturalTime(x);
		g.at(Column.TX_FLAGS).count((x.getAccount() != null ? ACCOUNT : 0) | (x.getState() != TxState.CLOSED ? STATE : 0)
			| (x.getPool() != Pool.FLIP ? POOL : 0) | (x.getCost() != null ? COST : 0) | (x.getProceeds() != null ? PROCEEDS : 0)
			| (x.getProfit() != null ? PROFIT : 0) | (x.getOpenedAt() != null ? OPENED : 0) | (x.getWriteoffMode() != null ? WRITEOFF : 0)
			| (x.getReason() != null ? REASON : 0) | (x.getProvenance() == null ? 0 : decision == null ? PROVENANCE : DECISION)
			| (x.getSupersedes() != null ? SUPERSEDES : 0) | (x.getCreatedAt() != null ? CREATED : 0)
			| (arrivedAt != natural ? ARRIVAL : 0) | (remote ? REMOTE : 0) | (usualItem ? 0 : ITEMS) | (untagged ? UNTAGGED : 0));
		if (!usualItem)
		{
			ColumnOut c = g.at(Column.TX_ITEMS);
			c.count(items.length);
			long previous = item;
			for (int i : items)
			{
				c.num(i - previous);
				previous = i;
			}
		}
		g.at(Column.TX_CLOSED).num(x.getClosedAt() - legs.closed(lastClosed));
		lastClosed = x.getClosedAt();
		if (x.getCreatedAt() != null)
		{
			g.at(Column.TX_CREATED).num(x.getCreatedAt() - lastCreated);
			lastCreated = x.getCreatedAt();
		}
		writeTexts(x, decision == null);
		writeMoney(x);
		if (x.getOpenedAt() != null)
		{
			g.at(Column.TX_OPENED).num(x.getOpenedAt() - legs.opened(x.getClosedAt()));
		}
		if (arrivedAt != natural)
		{
			g.at(Column.TX_ARRIVAL).num(arrivedAt - legs.arrived(x.getClosedAt()));
		}
	}

	private void writeTexts(TransactionRecord x, boolean provenance)
	{
		g.text(Column.TX_TEXT, x.getType().wire());
		g.text(Column.TX_TEXT, x.getMethod().wire());
		if (x.getAccount() != null)
		{
			g.text(Column.TX_TEXT, x.getAccount());
		}
		if (x.getState() != TxState.CLOSED)
		{
			g.text(Column.TX_TEXT, x.getState().wire());
		}
		if (x.getPool() != Pool.FLIP)
		{
			g.text(Column.TX_TEXT, x.getPool().wire());
		}
		if (x.getWriteoffMode() != null)
		{
			g.text(Column.TX_TEXT, x.getWriteoffMode().wire());
		}
		if (x.getReason() != null)
		{
			g.text(Column.TX_TEXT, x.getReason());
		}
		if (x.getProvenance() != null && provenance)
		{
			g.text(Column.TX_TEXT, x.getProvenance());
		}
	}

	private void writeMoney(TransactionRecord x)
	{
		if (x.getCost() != null)
		{
			g.at(Column.TX_COST).num(x.getCost() - legs.cost());
		}
		if (x.getProceeds() != null)
		{
			g.at(Column.TX_PROCEEDS).num(x.getProceeds() - legs.proceeds());
		}
		g.at(Column.TX_TAX).num(x.getTax() - legs.tax());
		g.at(Column.TX_OTHER_COST).num(x.getOtherCost());
		g.at(Column.TX_RETAINED).num(x.getRetained());
		if (x.getProfit() != null)
		{
			g.at(Column.TX_PROFIT).num(x.getProfit() - profit(zero(x.getProceeds()), x.getTax(), zero(x.getCost()), x.getOtherCost(),
				x.getRetained()));
		}
	}

	private void writeLegs(List<Leg> inputs, List<Leg> outputs)
	{
		legs.start(inputs.size(), outputs.size());
		g.at(Column.TX_LEGS).count(inputs.size());
		g.at(Column.TX_LEGS).count(outputs.size());
		int i = 0;
		for (Leg l : inputs)
		{
			writeLeg(i++, l);
		}
		for (Leg l : outputs)
		{
			writeLeg(i++, l);
		}
	}

	/** {@link Column#TX_SEQ}: 0 for a ref kept whole, else 1 + the seq of the fill it names. */
	private void writeLeg(int i, Leg l)
	{
		String ref = l.getRef();
		int seq = fillSeq(ref);
		int fill = Facts.NONE;
		if (seq < 0)
		{
			g.id(Column.TX_REF, ref);
			g.at(Column.TX_SEQ).count(0);
		}
		else
		{
			int trade = g.id(Column.TX_REF, ref.substring(FILL_REF.length(), ref.lastIndexOf(':')));
			g.at(Column.TX_SEQ).count(1L + seq);
			fill = g.facts.fillOf(trade, seq);
		}
		legs.fill[i] = fill;
		legs.from[i] = l.getFrom();
		legs.to[i] = l.getTo();
		if (fill == Facts.NONE)
		{
			g.at(Column.TX_FROM).num(l.getFrom());
			g.at(Column.TX_TO).num(l.getTo() - l.getFrom());
		}
		else
		{
			g.at(Column.TX_FROM).num(l.getFrom() - g.facts.used[fill]);
			g.at(Column.TX_TO).num(g.facts.qty[fill] - l.getTo());
			g.facts.used[fill] = l.getTo();
		}
	}

	/** The seq of a {@code f:<trade>:<seq>} ref, -1 for any other (one that wouldn't come back exactly included). */
	private static int fillSeq(String ref)
	{
		int colon = ref.lastIndexOf(':');
		int digits = ref.length() - colon - 1;
		if (!ref.startsWith(FILL_REF) || colon < FILL_REF.length() || digits < 1 || digits > 9
			|| (digits > 1 && ref.charAt(colon + 1) == '0'))
		{
			return -1;
		}
		int seq = 0;
		for (int i = colon + 1; i < ref.length(); i++)
		{
			char c = ref.charAt(i);
			if (c < '0' || c > '9')
			{
				return -1;
			}
			seq = seq * 10 + c - '0';
		}
		return seq;
	}

	/** Reads the transaction rows in order. */
	static final class In
	{
		private final GroupIn g;
		private final Facts facts;
		private final Legs legs;
		private int[] refs = new int[8];
		private int[] seqs = new int[8];
		private final ColumnIn flags;
		private final ColumnIn ids;
		private final ColumnIn legCounts;
		private final ColumnIn refColumn;
		private final ColumnIn seqColumn;
		private final ColumnIn froms;
		private final ColumnIn tos;
		private final ColumnIn links;
		private final ColumnIn itemColumn;
		private final ColumnIn closedAts;
		private final ColumnIn createdAts;
		private final LateColumn texts;
		private final LateColumn costs;
		private final LateColumn proceeds;
		private final LateColumn taxes;
		private final LateColumn otherCosts;
		private final LateColumn retained;
		private final LateColumn profits;
		private final LateColumn openedAts;
		private final LateColumn arrivals;
		private long lastClosed;
		private long lastCreated;

		In(GroupIn g)
		{
			this.g = g;
			this.facts = g.facts();
			this.legs = new Legs(facts);
			this.flags = g.at(Column.TX_FLAGS);
			this.ids = g.at(Column.TX_ID);
			this.legCounts = g.at(Column.TX_LEGS);
			this.refColumn = g.at(Column.TX_REF);
			this.seqColumn = g.at(Column.TX_SEQ);
			this.froms = g.at(Column.TX_FROM);
			this.tos = g.at(Column.TX_TO);
			this.links = g.at(Column.TX_LINK);
			this.itemColumn = g.at(Column.TX_ITEMS);
			this.closedAts = g.at(Column.TX_CLOSED);
			this.createdAts = g.at(Column.TX_CREATED);
			this.texts = new LateColumn(g, Column.TX_TEXT);
			this.costs = new LateColumn(g, Column.TX_COST);
			this.proceeds = new LateColumn(g, Column.TX_PROCEEDS);
			this.taxes = new LateColumn(g, Column.TX_TAX);
			this.otherCosts = new LateColumn(g, Column.TX_OTHER_COST);
			this.retained = new LateColumn(g, Column.TX_RETAINED);
			this.profits = new LateColumn(g, Column.TX_PROFIT);
			this.openedAts = new LateColumn(g, Column.TX_OPENED);
			this.arrivals = new LateColumn(g, Column.TX_ARRIVAL);
		}

		/** The next row; null when the filter wants none of its items, or nothing here ({@code reached} false). */
		JournalLines.Decoded next(RowFilter filter, boolean reached)
		{
			int f = flags.size();
			int id = g.ids().use(ids);
			readLegs();
			int decision = (f & DECISION) != 0 ? g.ids().use(links) : 0;
			int supersedes = (f & SUPERSEDES) != 0 ? g.ids().use(links) : 0;
			int[] items = (f & ITEMS) != 0 ? readItems(legs.item()) : new int[]{legs.item()};
			long closed = closedAts.num() + legs.closed(lastClosed);
			lastClosed = closed;
			if ((f & CREATED) != 0)
			{
				lastCreated += createdAts.num();
			}
			if (!reached || !filter.wantsAny(items))
			{
				pass(f);
				return null;
			}
			TransactionRecord.TransactionRecordBuilder b = TransactionRecord.builder().id(g.ids().text(id)).closedAt(closed)
				.createdAt((f & CREATED) != 0 ? lastCreated : null)
				.supersedes((f & SUPERSEDES) != 0 ? g.ids().text(supersedes) : null);
			readTexts(f, b);
			if ((f & DECISION) != 0)
			{
				b.provenance(DECIDED + g.ids().text(decision));
			}
			readMoney(f, b);
			b.openedAt((f & OPENED) != 0 ? openedAts.num() + legs.opened(closed) : null);
			long arrivedAt = (f & ARRIVAL) != 0 ? arrivals.num() + legs.arrived(closed) : (f & CREATED) != 0 ? lastCreated : closed;
			for (int i = 0; i < legs.count; i++)
			{
				String ref = g.ids().text(refs[i]);
				Leg l = new Leg(seqs[i] == 0 ? ref : FILL_REF + ref + ":" + (seqs[i] - 1), legs.from[i], legs.to[i]);
				if (i < legs.inputs)
				{
					b.input(l);
				}
				else
				{
					b.output(l);
				}
			}
			return g.known(new JournalLines.Decoded(b.build(), arrivedAt, items, (f & REMOTE) != 0, (f & UNTAGGED) != 0));
		}

		private void pass(int f)
		{
			texts.pass(2 + Integer.bitCount(f & TEXTS));
			costs.pass(f / COST & 1);
			proceeds.pass(f / PROCEEDS & 1);
			taxes.pass(1);
			otherCosts.pass(1);
			retained.pass(1);
			profits.pass(f / PROFIT & 1);
			openedAts.pass(f / OPENED & 1);
			arrivals.pass(f / ARRIVAL & 1);
		}

		private void readTexts(int f, TransactionRecord.TransactionRecordBuilder b)
		{
			b.type(g.en(texts.size(), TxKind::fromWire));
			b.method(g.en(texts.size(), Method::fromWire));
			if ((f & ACCOUNT) != 0)
			{
				b.account(texts.text());
			}
			if ((f & STATE) != 0)
			{
				b.state(g.en(texts.size(), TxState::fromWire));
			}
			if ((f & POOL) != 0)
			{
				b.pool(g.en(texts.size(), Pool::fromWire));
			}
			if ((f & WRITEOFF) != 0)
			{
				b.writeoffMode(g.en(texts.size(), WriteoffMode::fromWire));
			}
			if ((f & REASON) != 0)
			{
				b.reason(texts.text());
			}
			if ((f & PROVENANCE) != 0)
			{
				b.provenance(texts.text());
			}
		}

		private void readMoney(int f, TransactionRecord.TransactionRecordBuilder b)
		{
			long cost = (f & COST) != 0 ? costs.num() + legs.cost() : 0;
			long gained = (f & PROCEEDS) != 0 ? proceeds.num() + legs.proceeds() : 0;
			long tax = taxes.num() + legs.tax();
			long otherCost = otherCosts.num();
			long kept = retained.num();
			b.cost((f & COST) != 0 ? cost : null).proceeds((f & PROCEEDS) != 0 ? gained : null).tax(tax).otherCost(otherCost).retained(kept)
				.profit((f & PROFIT) != 0 ? profits.num() + profit(gained, tax, cost, otherCost, kept) : null);
		}

		private void readLegs()
		{
			int inputs = legCounts.size();
			int outputs = legCounts.size();
			if ((long) inputs + outputs > refColumn.b.length)
			{
				throw new IndexOutOfBoundsException(inputs + " + " + outputs + " legs");
			}
			legs.start(inputs, outputs);
			if (legs.count > refs.length)
			{
				refs = new int[legs.count];
				seqs = new int[legs.count];
			}
			for (int i = 0; i < legs.count; i++)
			{
				refs[i] = g.ids().use(refColumn);
				seqs[i] = seqColumn.size();
				int fill = seqs[i] == 0 ? Facts.NONE : facts.fillOf(refs[i], seqs[i] - 1);
				long from = froms.num();
				long to = tos.num();
				if (fill == Facts.NONE)
				{
					to += from;
				}
				else
				{
					from += facts.used[fill];
					to = facts.qty[fill] - to;
					facts.used[fill] = to;
				}
				legs.fill[i] = fill;
				legs.from[i] = from;
				legs.to[i] = to;
			}
		}

		private int[] readItems(int expected)
		{
			int[] out = new int[itemColumn.sizeOfRest()];
			long previous = expected;
			for (int i = 0; i < out.length; i++)
			{
				previous += itemColumn.num();
				out[i] = (int) previous;
			}
			return out;
		}
	}
}
