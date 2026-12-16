package com.flippingutilities.v2.data;

import com.flippingutilities.model.Flip;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.HistoryManager;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.utilities.TimeRange;
import java.io.IOException;
import java.io.Writer;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * {@link HistoryCsv} over the 1.x files, until the journal store replaces it. Trades are the stored offers (one row per
 * trade, its last state); transactions are 1.x flips (sells matched with buys by the 1.x calculation); fills aren't
 * recorded by 1.x.
 */
public class V1HistoryCsv implements HistoryCsv
{
	private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_INSTANT;

	/** Account display name to its items. Called on the exporting thread; return copies or immutable views. */
	private final Supplier<Map<String, List<FlippingItem>>> accounts;

	public V1HistoryCsv(Supplier<Map<String, List<FlippingItem>>> accounts)
	{
		this.accounts = accounts;
	}

	@Override
	public String unavailableReason(Kind kind)
	{
		return kind == Kind.FILLS ? "Fills are recorded from 2.0 on" : null;
	}

	@Override
	public int write(Kind kind, String account, TimeRange range, Writer out) throws IOException
	{
		switch (kind)
		{
			case TRADES:
				return trades(account, range, out);
			case TRANSACTIONS:
				return flips(account, range, out);
			default:
				throw new IOException(unavailableReason(kind));
		}
	}

	private int trades(String account, TimeRange range, Writer out) throws IOException
	{
		HistoryCsv.row(out, "time_utc", "account", "item_id", "item", "side", "state", "quantity", "price_each",
			"total_gp", "trade_id");
		List<Object[]> rows = new ArrayList<>();
		for (Map.Entry<String, List<FlippingItem>> e : accounts.get().entrySet())
		{
			if (account != null && !account.equals(e.getKey()))
			{
				continue;
			}
			for (FlippingItem item : e.getValue())
			{
				for (OfferEvent o : item.getIntervalHistory(range))
				{
					if (o.isDeleted() || o.getCurrentQuantityInTrade() <= 0)
					{
						continue;
					}
					rows.add(new Object[]{o.getTime(), e.getKey(), item.getItemId(), item.getItemName(),
						o.isBuy() ? "buy" : "sell", o.getState(), o.getCurrentQuantityInTrade(), o.getPreTaxPrice(),
						o.getExactSpent(), o.getUuid()});
				}
			}
		}
		return writeSorted(rows, out);
	}

	private int flips(String account, TimeRange range, Writer out) throws IOException
	{
		HistoryCsv.row(out, "time_utc", "account", "item_id", "item", "quantity", "buy_each", "sell_each_after_tax",
			"tax_each", "profit_gp", "open");
		List<Object[]> rows = new ArrayList<>();
		for (Map.Entry<String, List<FlippingItem>> e : accounts.get().entrySet())
		{
			if (account != null && !account.equals(e.getKey()))
			{
				continue;
			}
			for (FlippingItem item : e.getValue())
			{
				// one account at a time, so no grouping by madeBy (null in files without fB)
				for (Flip f : HistoryManager.createFlips(item.getIntervalHistory(range)))
				{
					rows.add(new Object[]{f.getTime(), e.getKey(), item.getItemId(), item.getItemName(), f.getQuantity(),
						round(f.getBuyPrice()), round(f.getSellPrice()), f.getSellTaxPerItem(),
						Math.round((f.getSellPrice() - f.getBuyPrice()) * f.getQuantity()), f.isOngoing()});
				}
			}
		}
		return writeSorted(rows, out);
	}

	private static int writeSorted(List<Object[]> rows, Writer out) throws IOException
	{
		rows.sort(Comparator.comparing(r -> (Instant) r[0], Comparator.nullsFirst(Comparator.naturalOrder())));
		for (Object[] r : rows)
		{
			r[0] = r[0] == null ? "" : ISO.format((Instant) r[0]);
			HistoryCsv.row(out, r);
		}
		return rows.size();
	}

	/** Prices to 2 decimals (averages can be fractional); whole numbers print without decimals. */
	private static Object round(double v)
	{
		double r = Math.round(v * 100) / 100d;
		return r == Math.rint(r) ? (Object) (long) r : (Object) r;
	}
}
