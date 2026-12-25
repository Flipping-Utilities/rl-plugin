package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.JournalEntry;
import com.google.gson.JsonObject;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/** Two orders that came under one id ({@link TwoUnderOneId}): one PC's fills are on the site under it, the other PC's need an id of their own. */
public class TwoUnderOneIdTest
{
	private static final int ITEM = 560;

	private final List<JournalEntry> own = new ArrayList<>();
	private final List<JournalEntry> site = new ArrayList<>();
	private final List<JournalEntry> choices = new ArrayList<>();
	private long position;

	/** What a PC saw: units, when, and 1 when a login found them. */
	private void saw(List<JournalEntry> lines, boolean remote, TradeState state, long[]... seen)
	{
		long units = 0, at = 0;
		int seq = 0;
		for (long[] s : seen)
		{
			add(lines, remote, s[1], FillRecord.builder().tradeId("a").seq(seq++).itemId(ITEM).buy(true).qty(s[0] - units).spent((s[0] - units) * 100)
				.atMin(s[2] == 1 ? at : s[1]).atMax(s[1]).quality(s[2] == 1 ? Quality.OFFLINE : Quality.LIVE).build());
			units = s[0];
			at = s[1];
		}
		add(lines, remote, at, TradeRecord.builder().id("a").itemId(ITEM).buy(true).slot(3).offerPrice(100L).totalQty(1000).filledQty(units)
			.spent(units * 100).state(state).createdAt(5).updatedAt(at).ticksToFirstFill(1).source("plugin").build());
	}

	private void add(List<JournalEntry> to, boolean remote, long at, LedgerRecord r)
	{
		to.add(new JournalEntry(YearMonth.of(2026, 1), ++position, at, new int[]{ITEM}, r, false, remote));
	}

	private void writtenOff(int seq, long from, long to)
	{
		add(choices, false, 900, DecisionRecord.builder().id("d" + choices.size()).type(DecisionType.EDIT).op(DecisionOp.WRITEOFF).ref("f:a:" + seq)
			.from(from).to(to).madeAt(900L).origin(Origin.USER).build());
	}

	private JsonObject saved()
	{
		TwoUnderOneId two = new TwoUnderOneId();
		own.forEach(two::line);
		JsonObject o = new JsonObject();
		two.save(o);
		return o;
	}

	/** {@code <units>@<from>-<at>} of each fill of a trade, and the choices as {@code <ref> <from>-<to>}. */
	private static String said(List<StoredRecord> lines, String id)
	{
		List<String> out = new ArrayList<>();
		for (StoredRecord s : lines)
		{
			if (s.getRecord() instanceof FillRecord && ((FillRecord) s.getRecord()).getTradeId().equals(id))
			{
				FillRecord f = (FillRecord) s.getRecord();
				assertEquals("in order", out.size(), f.getSeq());
				out.add(f.getQty() + "@" + f.getAtMin() + "-" + f.getAtMax());
			}
			else if (s.getRecord() instanceof DecisionRecord)
			{
				DecisionRecord d = (DecisionRecord) s.getRecord();
				out.add(d.getRef() + " " + d.getFrom() + "-" + d.getTo());
			}
		}
		return String.join(", ", out);
	}

	private static TradeRecord trade(List<StoredRecord> lines, String id)
	{
		return lines.stream().map(StoredRecord::getRecord).filter(r -> r instanceof TradeRecord && ((TradeRecord) r).getId().equals(id))
			.map(r -> (TradeRecord) r).reduce(null, (x, y) -> y);
	}

	/** Both knew 90 of it. The site has its end; this PC found 410 of the next one, and saw 190 more come. */
	@Test
	public void theNextOneWasSeenHere()
	{
		saw(own, false, TradeState.ACTIVE, new long[]{90, 10, 0}, new long[]{410, 300, 1}, new long[]{600, 310, 0});
		saw(site, true, TradeState.COMPLETE, new long[]{90, 10, 0}, new long[]{1000, 200, 0});
		writtenOff(1, 100, 150);
		writtenOff(2, 0, 10);
		writtenOff(0, 0, 5);
		JsonObject saved = saved();
		String id = TwoUnderOneId.otherId(saved, site);
		assertNotNull(id);
		List<StoredRecord> out = TwoUnderOneId.split(saved, id, site, choices, 1000);
		assertEquals("what both had seen was of the one before; the 410 are of this one, and from after the other one's end",
			"410@200-300, 190@310-310, f:" + id + ":0 190-240, f:" + id + ":1 0-10", said(out, id));
		assertEquals(300, trade(out, id).getCreatedAt());
		assertNull(trade(out, id).getTicksToFirstFill());
		assertEquals(600, trade(out, id).getFilledQty());
	}

	/** The other way round: this PC saw the end of the one both knew, and synced later. */
	@Test
	public void theFirstOneEndedHere()
	{
		saw(own, false, TradeState.COMPLETE, new long[]{90, 10, 0}, new long[]{1000, 200, 0});
		saw(site, true, TradeState.ACTIVE, new long[]{90, 10, 0}, new long[]{410, 300, 1});
		JsonObject saved = saved();
		String id = TwoUnderOneId.otherId(saved, site);
		List<StoredRecord> out = TwoUnderOneId.split(saved, id, site, choices, 1000);
		assertEquals("90@10-10, 910@200-200", said(out, id));
		assertEquals(5, trade(out, id).getCreatedAt());
	}

	/** It found exactly what both had seen last: that is a sight of the next order too. */
	@Test
	public void foundWithAsManyUnits()
	{
		saw(own, false, TradeState.ACTIVE, new long[]{90, 10, 0}, new long[]{200, 310, 0});
		saw(site, true, TradeState.COMPLETE, new long[]{90, 10, 0}, new long[]{1000, 200, 0});
		JsonObject saved = saved();
		String id = TwoUnderOneId.otherId(saved, site);
		assertEquals("90@200-310, 110@310-310", said(TwoUnderOneId.split(saved, id, site, choices, 1000), id));
	}

	/** One order explains both: this PC's units are of it. */
	@Test
	public void oneOrder()
	{
		saw(own, false, TradeState.ACTIVE, new long[]{90, 10, 0}, new long[]{410, 300, 1});
		saw(site, true, TradeState.ACTIVE, new long[]{90, 10, 0}, new long[]{200, 200, 0});
		assertNull(TwoUnderOneId.otherId(saved(), site));
		assertNull("saved by an older version", TwoUnderOneId.otherId(new JsonObject(), Collections.emptyList()));
	}

	/** The site refused this PC's second fill, as the other PC's was there just before, and took its third one: that one isn't the other PC's. */
	@Test
	public void oneOrderWhereTheSiteTookAFillOfThisPc()
	{
		saw(own, false, TradeState.ACTIVE, new long[]{90, 10, 0}, new long[]{250, 300, 1}, new long[]{400, 310, 0});
		saw(site, true, TradeState.ACTIVE, new long[]{90, 10, 0}, new long[]{200, 200, 0});
		LedgerRecord taken = own.get(2).getRecord();
		add(site, true, 310, taken);
		assertNull(TwoUnderOneId.otherId(saved(), site));

		site.clear();
		saw(site, true, TradeState.CANCELLED, new long[]{90, 10, 0}, new long[]{200, 200, 0});
		add(site, true, 310, taken);
		assertNotNull("the other PC saw its end", TwoUnderOneId.otherId(saved(), site));
	}
}
