package com.flippingutilities.model;

import com.google.gson.Gson;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** What a 1.x client does with its account files, for the tests that play one next to 2.0. */
public final class In1x
{
	private In1x()
	{
	}

	/** An account's file as 1.x loads it: its backup when it can't be read, an empty account without either. */
	public static AccountData load(Path dir, String name, Gson gson)
	{
		for (String file : new String[]{name + ".json", name + ".backup.json"})
		{
			try (BufferedReader r = Files.newBufferedReader(dir.resolve(file)))
			{
				AccountData d = gson.fromJson(r, AccountData.class);
				if (d != null)
				{
					return d;
				}
			}
			catch (IOException | RuntimeException e)
			{
				// the next one
			}
		}
		return new AccountData();
	}

	/** Every account of a folder by name, its offers with their ids. */
	public static Map<String, AccountData> loadAll(Path dir, Gson gson) throws IOException
	{
		Map<String, AccountData> out = new TreeMap<>();
		List<String> names;
		try (Stream<Path> files = Files.list(dir))
		{
			names = files.map(p -> p.getFileName().toString())
				.filter(com.flippingutilities.v2.storage.SpecialFiles::looksLikeAccount).collect(Collectors.toList());
		}
		for (String n : names)
		{
			AccountData d = load(dir, n.substring(0, n.length() - ".json".length()), gson);
			d.getTrades().forEach(FlippingItem::addMissingIds);
			out.put(n.substring(0, n.length() - ".json".length()), d);
		}
		return out;
	}

	public static OfferEvent copy(OfferEvent o)
	{
		OfferEvent c = new OfferEvent(o.getUuid(), o.isBuy(), o.getItemId(), o.getCurrentQuantityInTrade(), o.getPreTaxPrice(),
			o.getTime(), o.getSlot(), o.getState(), o.getTickArrivedAt(), o.getTicksSinceFirstOffer(), o.getTotalQuantityInTrade(),
			o.getTradeStartedAt(), o.isBeforeLogin(), o.getMadeBy(), o.getItemName(), o.getListedPrice(), o.getSpent(),
			OfferEvent.exactAveragePrice(o.getExactSpent(), o.getCurrentQuantityInTrade()));
		c.setFirstSeenAt(o.getFirstSeenAt());
		c.setTicksToFirstFillOverride(o.getTicksToFirstFillOverride());
		c.setNote(o.getNote());
		c.setExcluded(o.isExcluded());
		c.setDeleted(o.isDeleted());
		c.setModifiedAt(o.getModifiedAt());
		c.setSource(o.getSource());
		c.setRev(o.getRev());
		return c;
	}

	/**
	 * A new snapshot of an order: it replaces the slot's earlier ones and, in the 2.0 betas' 1.x, takes over the id (and
	 * the start and the user's edits) of the one it continues.
	 */
	public static void record(List<OfferEvent> history, OfferEvent now)
	{
		OfferEvent replaced = null;
		for (int i = history.size() - 1; i >= 0; i--)
		{
			OfferEvent before = history.get(i);
			if (before.getSlot() != now.getSlot() || before.isBuy() != now.isBuy())
			{
				continue;
			}
			if (before.isComplete())
			{
				break;
			}
			history.remove(i);
			replaced = replaced == null ? before : replaced;
		}
		if (replaced != null && continues(replaced, now))
		{
			now.setUuid(replaced.getUuid());
			if (now.getTradeStartedAt() == null)
			{
				now.setTradeStartedAt(replaced.getTradeStartedAt());
				if (replaced.getTradeStartedAt() == null)
				{
					now.setFirstSeenAt(replaced.getCreatedAt() == null ? null : replaced.getCreatedAt().toEpochMilli());
				}
			}
			if (replaced.getCurrentQuantityInTrade() > 0)
			{
				int first = replaced.getTicksToFirstFill();
				now.setTicksToFirstFillOverride(first == now.getTicksSinceFirstOffer() && !now.isBeforeLogin() ? null : first);
			}
			now.setNote(replaced.getNote());
			now.setExcluded(replaced.isExcluded());
			now.setModifiedAt(replaced.getModifiedAt());
			now.setSource(replaced.getSource());
			now.setRev(replaced.getRev());
		}
		history.add(now);
	}

	private static boolean continues(OfferEvent before, OfferEvent now)
	{
		return before.getItemId() == now.getItemId() && before.isBuy() == now.isBuy()
			&& before.getTotalQuantityInTrade() == now.getTotalQuantityInTrade()
			&& before.getCurrentQuantityInTrade() <= now.getCurrentQuantityInTrade();
	}
}
