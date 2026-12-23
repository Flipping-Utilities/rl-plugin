package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import com.flippingutilities.v2.storage.fills.OfferSeen;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * What a client recorded into an account's folder that stood there only while the real one was being swapped ({@code
 * <hash>.replaced-<t>}): it belongs to the history that took its place.
 * <ul>
 *   <li>Its orders (inbox, {@code slots.json}, {@code pending-*.json}) go to {@code accounts/.pending/<hash>} as offers seen, and the
 *   account's next player records them. Not as the inbox's fills: that folder was empty, so an order the history knows already was
 *   counted there from its first unit. As an offer, only what is new of it counts, and nothing counts twice when this runs again.</li>
 *   <li>Its {@code session.json} replaces the account's when it is newer.</li>
 * </ul>
 */
@Slf4j
public final class Replaced
{
	/** Offers waiting for an account's player, in {@code accounts/} ({@code PreAccountStore}). */
	public static final String WAITING = ".pending";
	private static final String SESSION = "session.json";
	private static final String SAVED_AT = "savedAt";
	/** In a folder whose content was carried over. */
	private static final String DONE = "carried-over";
	private static final Pattern PENDING = Pattern.compile("pending-.*\\.json");
	private static final Pattern INBOX = Pattern.compile("inbox-\\d+\\.jsonl");

	private Replaced()
	{
	}

	/** A free name for what stands in the account's place. */
	static Filepath asideFor(Filepath account, long now)
	{
		String name = account.getFileName() + ".replaced-" + now;
		Filepath aside = account.getParent().joinSegment(name);
		for (int i = 2; aside.exists(); i++)
		{
			aside = account.getParent().joinSegment(name + "-" + i);
		}
		return aside;
	}

	/** Every folder that stood in the account's place, once the account is there. A failure is logged; the next start tries again. */
	static void carryOver(Filepath account)
	{
		String prefix = account.getFileName() + ".replaced-";
		try
		{
			List<Filepath> found;
			try (Stream<Filepath> files = Dirs.listing(account.getParent()))
			{
				found = files.filter(f -> f.getFileName().startsWith(prefix) && f.isDirectory() && !f.joinSegment(DONE).exists())
					.sorted().collect(Collectors.toList());
			}
			for (Filepath f : found)
			{
				carry(f, account);
				AtomicFiles.write(f, DONE, new byte[0], false);
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: couldn't carry over what was recorded while its folder was away; the next start does it",
				account.getFileName(), e);
		}
	}

	/** Everything recorded in this folder is in the history: it was carried over, and the account's player has recorded what waited. */
	public static boolean isRecorded(Filepath replaced) throws IOException
	{
		String name = replaced.getFileName();
		Filepath waiting = replaced.getParent().joinSegment(WAITING).joinSegment(name.substring(0, name.indexOf('.')));
		return replaced.joinSegment(DONE).exists() && files(waiting, Pattern.compile(Pattern.quote(name) + "\\..*")).isEmpty();
	}

	/** Carries over what was recorded in {@code from}. Doing it again changes nothing. */
	public static void carry(Filepath from, Filepath account) throws IOException
	{
		List<OfferSeen> offers = new ArrayList<>(orders(from));
		for (Filepath f : files(from, PENDING))
		{
			JsonObject o = json(f);
			if (o != null && o.has("snapshots"))
			{
				offers.addAll(OfferSeen.fromJson(o.getAsJsonArray("snapshots")));
			}
		}
		if (!offers.isEmpty())
		{
			Filepath to = account.getParent().joinSegment(WAITING).joinSegment(account.getFileName());
			to.createDirectories();
			JsonObject o = new JsonObject();
			o.addProperty("v", 1);
			o.add("snapshots", OfferSeen.toJson(offers));
			AtomicFiles.write(to, from.getFileName() + ".json", o.toString().getBytes(StandardCharsets.UTF_8), true);
			log.info("account {}: {} offers recorded while its folder was away wait for its player", account.getFileName(),
				offers.size());
		}
		session(from, account);
	}

	/**
	 * The tracker's state (GE slots, session, last logout) is one per account, whichever folder it was saved in: what the newer of
	 * the two {@code session.json} says counts, and what only the older one says stays.
	 */
	public static void session(Filepath from, Filepath account) throws IOException
	{
		JsonObject theirs = json(from.joinSegment(SESSION));
		if (theirs == null)
		{
			return;
		}
		JsonObject own = json(account.joinSegment(SESSION));
		if (own == null)
		{
			own = theirs;
		}
		else
		{
			boolean newer = savedAt(theirs) > savedAt(own);
			for (Map.Entry<String, JsonElement> e : theirs.entrySet())
			{
				if (newer || !own.has(e.getKey()))
				{
					own.add(e.getKey(), e.getValue());
				}
			}
		}
		AtomicFiles.write(account, SESSION, own.toString().getBytes(StandardCharsets.UTF_8), true);
	}

	private static long savedAt(JsonObject session)
	{
		return session.has(SAVED_AT) ? session.get(SAVED_AT).getAsLong() : 0;
	}

	/** Each order as last seen there, whichever of the inbox and {@code slots.json} saw more of it. */
	private static List<OfferSeen> orders(Filepath dir) throws IOException
	{
		Map<String, TradeRecord> trades = new LinkedHashMap<>();
		Map<String, long[]> when = new LinkedHashMap<>();
		Map<String, Quality> quality = new LinkedHashMap<>();
		for (Filepath f : files(dir, INBOX))
		{
			for (String line : new String(AtomicFiles.read(f), StandardCharsets.UTF_8).split("\n"))
			{
				JsonObject batch = parse(line, f);
				if (batch == null || !batch.has("r"))
				{
					continue; // a last line cut short: slots.json has it still
				}
				for (JsonElement e : batch.getAsJsonArray("r"))
				{
					JournalLines.Decoded d = JournalLines.decode(e.toString(), 0);
					if (d.record instanceof TradeRecord)
					{
						seen(trades, (TradeRecord) d.record);
					}
					else if (d.record instanceof FillRecord)
					{
						FillRecord x = (FillRecord) d.record;
						range(when, x.getTradeId(), x.getAtMin(), x.getAtMax());
						quality.put(x.getTradeId(), x.getQuality());
					}
				}
			}
		}
		JsonObject slots = json(dir.joinSegment(FillCoalescer.FILE));
		if (slots != null && slots.has("trades"))
		{
			for (JsonElement e : slots.getAsJsonArray("trades"))
			{
				JsonObject j = e.getAsJsonObject();
				TradeRecord t = (TradeRecord) RecordCodec.fromJson(j.getAsJsonObject("t"));
				seen(trades, t);
				if (j.has("a0"))
				{
					range(when, t.getId(), j.get("a0").getAsLong(), j.get("a1").getAsLong());
					quality.put(t.getId(), Quality.fromWire(j.get("ql").getAsString()));
				}
			}
		}
		List<OfferSeen> out = new ArrayList<>();
		for (TradeRecord t : trades.values())
		{
			long[] w = when.getOrDefault(t.getId(), new long[]{t.getUpdatedAt(), t.getUpdatedAt()});
			out.add(new OfferSeen(t, w[0], w[1], quality.getOrDefault(t.getId(), Quality.LIVE), OfferSeen.Start.RUNNING));
		}
		return out;
	}

	private static void seen(Map<String, TradeRecord> trades, TradeRecord t)
	{
		trades.merge(t.getId(), t, (a, b) -> b.getFilledQty() >= a.getFilledQty() ? b : a);
	}

	private static void range(Map<String, long[]> when, String id, long from, long to)
	{
		when.merge(id, new long[]{from, to}, (a, b) -> new long[]{Math.min(a[0], b[0]), Math.max(a[1], b[1])});
	}

	private static List<Filepath> files(Filepath dir, Pattern name) throws IOException
	{
		if (!dir.exists())
		{
			return Collections.emptyList();
		}
		try (Stream<Filepath> files = Dirs.listing(dir))
		{
			return files.filter(f -> name.matcher(f.getFileName()).matches()).sorted().collect(Collectors.toList());
		}
	}

	private static JsonObject json(Filepath f) throws IOException
	{
		return f.exists() ? parse(new String(AtomicFiles.read(f), StandardCharsets.UTF_8), f) : null;
	}

	@SuppressWarnings("deprecation")
	private static JsonObject parse(String text, Filepath f)
	{
		if (text.trim().isEmpty())
		{
			return null;
		}
		try
		{
			return new JsonParser().parse(text).getAsJsonObject();
		}
		catch (RuntimeException e)
		{
			log.warn("{}: unreadable, not carried over (it stays there)", f, e);
			return null;
		}
	}
}
