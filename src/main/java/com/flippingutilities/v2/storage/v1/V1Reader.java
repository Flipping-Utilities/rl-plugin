package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.v2.model.SameOrder;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Streaming reader of a v1 account file ({@code <rsn>.json}, a Gson-serialized {@code AccountData}). It never builds
 * the whole object graph (Novitas: 44 MB of heap through Gson), accepts every shape old plugin versions wrote
 * (missing fields, both {@code Instant} encodings: epoch-millis numbers and reflective {@code {"seconds","nanos"}}
 * objects, plus ISO strings), and skips fields it doesn't know. Any syntax error propagates: a file that doesn't
 * parse to the end is never treated as complete.
 */
public final class V1Reader
{
	/** Receives the file's content in file order. */
	public interface Visitor
	{
		/** One {@code FlippingItem}: its offers in stored order. */
		void item(int itemId, String name, String flippedBy, List<V1Offer> offers) throws IOException;

		default void lastOffer(int slot, V1Offer offer)
		{
		}

		default void field(String name, Object value)
		{
		}
	}

	/** Top-level facts of a file. */
	public static final class Summary
	{
		public Integer version;
		public String accountId;
		public int items;
		public int offers;
		public int recipeFlipGroups;
		/** When 1.x made the newest recipe flip, epoch ms; 0: none. */
		public long newestRecipe;
		/** The units of each sale (1.x's id) that are in recipe flips. */
		public final Map<String, Long> soldInRecipes = new HashMap<>();
		/** The purchases (1.x's id) recipe flips are made of. */
		public final java.util.Set<String> boughtForRecipes = new java.util.HashSet<>();
		public int encodings;
		public Long lastStoredAt;
		/**
		 * {@code AccountData.lastModifiedAt}: no 1.x version ever changes it, so a 1.x save carries the value of the
		 * file it loaded. 2.0 stamps each v1 write with a unique value: it tells which write a 1.x copy descends from.
		 */
		public Long lastModifiedAt;
		public final Map<Integer, V1Offer> lastOffers = new HashMap<>();
		/** The file has {@link #lastOffers}, be there one or none. */
		boolean saysSlots;

		/**
		 * The slot can have held {@code o}, the file's last offer of it, still when 1.x looked last. 1.x keeps what it last saw in each
		 * slot, also an offer with nothing filled, and forgets it when the slot is emptied in front of it.
		 */
		boolean stillThere(V1Offer o)
		{
			V1Offer last = lastOffers.get(o.slot);
			return !saysSlots || last != null && last.isActive() && SameOrder.fits(V1Sync.seen(o), V1Sync.seen(last));
		}
	}

	private V1Reader()
	{
	}

	public static Summary read(InputStream in, Visitor visitor) throws IOException
	{
		Summary s = new Summary();
		try (JsonReader r = new JsonReader(new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8),
			1 << 16)))
		{
			r.setLenient(false);
			r.beginObject();
			while (r.hasNext())
			{
				String name = r.nextName();
				switch (name)
				{
					case "version":
						s.version = nullableInt(r);
						break;
					case "accountId":
						s.accountId = nullableString(r);
						break;
					case "lastStoredAt":
						s.lastStoredAt = instant(r, null);
						break;
					case "lastModifiedAt":
						s.lastModifiedAt = instant(r, null);
						break;
					case "trades":
						readTrades(r, s, visitor);
						break;
					case "lastOffers":
						readLastOffers(r, s, visitor);
						break;
					case "recipeFlipGroups":
						readRecipes(r, s);
						break;
					default:
						r.skipValue();
				}
			}
			r.endObject();
			if (r.peek() != JsonToken.END_DOCUMENT)
			{
				throw new IOException("trailing data after the account object");
			}
		}
		return s;
	}

	private static void readTrades(JsonReader r, Summary s, Visitor visitor) throws IOException
	{
		if (r.peek() == JsonToken.NULL)
		{
			r.nextNull();
			return;
		}
		r.beginArray();
		while (r.hasNext())
		{
			int itemId = 0;
			String itemName = null;
			String flippedBy = null;
			List<V1Offer> offers = new ArrayList<>();
			r.beginObject();
			while (r.hasNext())
			{
				String name = r.nextName();
				switch (name)
				{
					case "id":
						itemId = r.nextInt();
						break;
					case "name":
						itemName = nullableString(r);
						break;
					case "fB":
						flippedBy = nullableString(r);
						break;
					case "h":
						readHistory(r, offers, s);
						break;
					default:
						r.skipValue();
				}
			}
			r.endObject();
			s.items++;
			s.offers += offers.size();
			visitor.item(itemId, itemName, flippedBy, offers);
		}
		r.endArray();
	}

	private static void readHistory(JsonReader r, List<V1Offer> offers, Summary s) throws IOException
	{
		if (r.peek() == JsonToken.NULL)
		{
			r.nextNull();
			return;
		}
		r.beginObject();
		while (r.hasNext())
		{
			if (r.nextName().equals("sO") && r.peek() != JsonToken.NULL)
			{
				r.beginArray();
				while (r.hasNext())
				{
					V1Offer o = offer(r);
					s.encodings |= o.encodings;
					offers.add(o);
				}
				r.endArray();
			}
			else
			{
				r.skipValue();
			}
		}
		r.endObject();
	}

	private static void readLastOffers(JsonReader r, Summary s, Visitor visitor) throws IOException
	{
		if (r.peek() == JsonToken.NULL)
		{
			r.nextNull();
			return;
		}
		r.beginObject();
		s.saysSlots = true;
		while (r.hasNext())
		{
			String key = r.nextName();
			if (r.peek() == JsonToken.NULL)
			{
				r.nextNull();
				continue;
			}
			V1Offer o = offer(r);
			try
			{
				int slot = Integer.parseInt(key);
				s.lastOffers.put(slot, o);
				visitor.lastOffer(slot, o);
			}
			catch (NumberFormatException e)
			{
				// not a slot: ignore
			}
		}
		r.endObject();
	}

	static V1Offer offer(JsonReader r) throws IOException
	{
		V1Offer o = new V1Offer();
		r.beginObject();
		while (r.hasNext())
		{
			String name = r.nextName();
			if (r.peek() == JsonToken.NULL)
			{
				r.nextNull();
				continue;
			}
			switch (name)
			{
				case "uuid":
					o.uuid = r.nextString();
					break;
				case "b":
					o.buy = r.nextBoolean();
					break;
				case "id":
					o.itemId = r.nextInt();
					break;
				case "cQIT":
					o.filled = r.nextLong();
					break;
				case "p":
					o.price = (long) r.nextDouble();
					break;
				case "pE":
					o.exactPrice = r.nextDouble();
					break;
				case "t":
					o.time = instant(r, o);
					break;
				case "s":
					o.slot = r.nextInt();
					break;
				case "st":
					o.state = r.nextString();
					break;
				case "tAA":
					o.tickArrivedAt = r.nextInt();
					break;
				case "tSFO":
					o.ticksSinceFirstOffer = (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, r.nextLong()));
					break;
				case "tQIT":
					o.total = r.nextLong();
					break;
				case "tradeStartedAt":
					o.tradeStartedAt = instant(r, o);
					break;
				case "beforeLogin":
					o.beforeLogin = r.nextBoolean();
					break;
				case "cA":
					o.firstSeenAt = r.nextLong();
					break;
				case "tTFF":
					o.ticksToFirstFillOverride = (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE,
						r.nextLong()));
					break;
				case "n":
					o.note = r.nextString();
					break;
				case "x":
					o.excluded = r.nextBoolean();
					break;
				case "del":
					o.deleted = r.nextBoolean();
					break;
				case "mA":
					o.modifiedAt = r.nextLong();
					break;
				case "src":
					o.source = r.nextString();
					break;
				case "r":
					o.rev = r.nextLong();
					break;
				default:
					r.skipValue();
			}
		}
		r.endObject();
		return o;
	}

	/** Every Instant encoding the plugin ever wrote: epoch-ms number, {seconds,nanos} object, ISO-8601 string. */
	static Long instant(JsonReader r, V1Offer o) throws IOException
	{
		JsonToken t = r.peek();
		if (t == JsonToken.NULL)
		{
			r.nextNull();
			return null;
		}
		if (t == JsonToken.NUMBER)
		{
			mark(o, V1Offer.ENC_MILLIS);
			return r.nextLong();
		}
		if (t == JsonToken.STRING)
		{
			String s = r.nextString();
			mark(o, V1Offer.ENC_ISO);
			try
			{
				return Instant.parse(s).toEpochMilli();
			}
			catch (DateTimeParseException e)
			{
				try
				{
					return Long.parseLong(s);
				}
				catch (NumberFormatException e2)
				{
					throw new IOException("unreadable timestamp " + s, e);
				}
			}
		}
		if (t == JsonToken.BEGIN_OBJECT)
		{
			mark(o, V1Offer.ENC_OBJECT);
			long seconds = 0;
			long nanos = 0;
			r.beginObject();
			while (r.hasNext())
			{
				String n = r.nextName();
				if (n.equals("seconds") || n.equals("epochSecond"))
				{
					seconds = r.nextLong();
				}
				else if (n.equals("nanos") || n.equals("nano"))
				{
					nanos = r.nextLong();
				}
				else
				{
					r.skipValue();
				}
			}
			r.endObject();
			return seconds * 1000 + nanos / 1_000_000;
		}
		throw new IOException("unexpected timestamp token " + t);
	}

	private static void mark(V1Offer o, int enc)
	{
		if (o != null)
		{
			o.encodings |= enc;
		}
	}

	private static Integer nullableInt(JsonReader r) throws IOException
	{
		if (r.peek() == JsonToken.NULL)
		{
			r.nextNull();
			return null;
		}
		return r.nextInt();
	}

	private static String nullableString(JsonReader r) throws IOException
	{
		if (r.peek() == JsonToken.NULL)
		{
			r.nextNull();
			return null;
		}
		return r.nextString();
	}

	private static void readRecipes(JsonReader r, Summary s) throws IOException
	{
		if (r.peek() == JsonToken.NULL)
		{
			r.nextNull();
			return;
		}
		r.beginArray();
		while (r.hasNext())
		{
			s.recipeFlipGroups++;
			if (enters(r, "recipeFlips", JsonToken.BEGIN_ARRAY))
			{
				r.beginArray();
				while (r.hasNext())
				{
					readRecipe(r, s);
				}
				r.endArray();
				leave(r);
			}
		}
		r.endArray();
	}

	private static void readRecipe(JsonReader r, Summary s) throws IOException
	{
		if (r.peek() != JsonToken.BEGIN_OBJECT)
		{
			r.skipValue();
			return;
		}
		r.beginObject();
		while (r.hasNext())
		{
			String field = r.nextName();
			if (field.equals("timeOfCreation"))
			{
				Long at = instant(r, null);
				s.newestRecipe = Math.max(s.newestRecipe, at == null ? 0 : at);
			}
			else if ((field.equals("outputs") || field.equals("inputs")) && r.peek() == JsonToken.BEGIN_OBJECT)
			{
				r.beginObject();
				while (r.hasNext())
				{
					r.nextName(); // (the item)
					readParts(r, field.equals("outputs") ? (id, n) -> s.soldInRecipes.merge(id, n, Long::sum) : (id, n) -> s.boughtForRecipes.add(id));
				}
				r.endObject();
			}
			else
			{
				r.skipValue();
			}
		}
		r.endObject();
	}

	/** The orders of an item in a recipe flip, by their id. */
	private static void readParts(JsonReader r, java.util.function.BiConsumer<String, Long> parts) throws IOException
	{
		if (r.peek() != JsonToken.BEGIN_OBJECT)
		{
			r.skipValue();
			return;
		}
		r.beginObject();
		while (r.hasNext())
		{
			String id = r.nextName();
			if (r.peek() != JsonToken.BEGIN_OBJECT)
			{
				r.skipValue();
				continue;
			}
			long units = 0;
			r.beginObject();
			while (r.hasNext())
			{
				if (r.nextName().equals("amountConsumed") && r.peek() == JsonToken.NUMBER)
				{
					units = r.nextLong();
				}
				else
				{
					r.skipValue();
				}
			}
			r.endObject();
			parts.accept(id, units);
		}
		r.endObject();
	}

	/** At the value of this field of the next object ({@link #leave} afterwards). False: read past it, it has none. */
	private static boolean enters(JsonReader r, String field, JsonToken type) throws IOException
	{
		if (r.peek() != JsonToken.BEGIN_OBJECT)
		{
			r.skipValue();
			return false;
		}
		r.beginObject();
		while (r.hasNext())
		{
			if (r.nextName().equals(field) && (type == null || r.peek() == type))
			{
				return true;
			}
			r.skipValue();
		}
		r.endObject();
		return false;
	}

	private static void leave(JsonReader r) throws IOException
	{
		while (r.hasNext())
		{
			r.nextName();
			r.skipValue();
		}
		r.endObject();
	}
}
