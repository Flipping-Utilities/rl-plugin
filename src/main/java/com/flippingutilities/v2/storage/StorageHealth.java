package com.flippingutilities.v2.storage;

import com.google.gson.JsonObject;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts storage corruption and recovery events for one account store. The W10 self-check reports them; the beta
 * goal is zero. Counters are cumulative across sessions: they are persisted in {@code account.json} ("health") by
 * the lease holder and merged back on open.
 */
public final class StorageHealth
{
	public enum Event
	{
		/** A complete journal line that isn't valid JSON or isn't a valid record. Kept verbatim, skipped. */
		MALFORMED_LINE,
		/** A line whose record kind this version doesn't know (a newer plugin's). Kept verbatim, skipped. */
		UNKNOWN_KIND,
		/** A record that decodes but fails single-record validation. Kept verbatim, skipped. */
		INVALID_RECORD,
		/** A journal whose last line had no newline at open/seal (a crash mid-write). The fragment is saved aside. */
		TORN_TAIL_REPAIRED,
		/** A damaged part of a closed month (or all of it); the rest is read. */
		MONTH_DAMAGED,
		/** index.json.gz was missing, unreadable or stale and was rebuilt from the journals. */
		INDEX_REBUILT,
		/** lots.json.gz or totals.json.gz was unreadable and was ignored (rebuilt by the engine). */
		LOTS_UNREADABLE,
		/** account.json was unreadable and its .bak copy (or defaults) was used. */
		STATE_UNREADABLE,
		/** A leftover temporary file from an interrupted write was removed. */
		STALE_TMP_REMOVED,
		/** A file written by a newer schema: the account is read-only for this build. */
		NEWER_SCHEMA,
		/** The v1 file couldn't be read safely, so the import or escape hatch was skipped (never written over). */
		V1_UNREADABLE,
		/** Pending fills (slots.json) were recovered after a crash. Not corruption; a recovery count. */
		FILLS_RECOVERED,
		/** A sealed month failed its read-back check; the plain journal was kept. */
		SEAL_VERIFY_FAILED
	}

	private final Map<Event, AtomicLong> counts = new EnumMap<>(Event.class);

	public StorageHealth()
	{
		for (Event e : Event.values())
		{
			counts.put(e, new AtomicLong());
		}
	}

	public void count(Event e)
	{
		counts.get(e).incrementAndGet();
	}

	public void count(Event e, long n)
	{
		counts.get(e).addAndGet(n);
	}

	public long get(Event e)
	{
		return counts.get(e).get();
	}

	/** Events that mean data was damaged (excludes recoveries and newer-version notices). */
	public long corruptionEvents()
	{
		return get(Event.MALFORMED_LINE) + get(Event.INVALID_RECORD) + get(Event.TORN_TAIL_REPAIRED)
			+ get(Event.MONTH_DAMAGED) + get(Event.STATE_UNREADABLE) + get(Event.LOTS_UNREADABLE)
			+ get(Event.SEAL_VERIFY_FAILED) + get(Event.V1_UNREADABLE);
	}

	public JsonObject toJson()
	{
		JsonObject o = new JsonObject();
		for (Map.Entry<Event, AtomicLong> e : counts.entrySet())
		{
			if (e.getValue().get() != 0)
			{
				o.addProperty(e.getKey().name().toLowerCase(), e.getValue().get());
			}
		}
		return o;
	}

	/** Adds counts persisted by an earlier session (unknown names are ignored). */
	public void merge(JsonObject o)
	{
		if (o == null)
		{
			return;
		}
		for (Event e : Event.values())
		{
			String key = e.name().toLowerCase();
			if (o.has(key) && o.get(key).isJsonPrimitive())
			{
				counts.get(e).addAndGet(o.get(key).getAsLong());
			}
		}
	}

	@Override
	public String toString()
	{
		return toJson().toString();
	}
}
