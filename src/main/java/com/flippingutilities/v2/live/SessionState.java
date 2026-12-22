package com.flippingutilities.v2.live;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import lombok.Builder;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.GrandExchangeOfferState;

/**
 * What {@link GeOfferTracker} keeps across restarts, in the account's {@code session.json} (player-owned, beside the
 * runtime's {@code lastLogoutAt}/{@code lastSeenAt}, which it leaves alone): the order in each GE slot with its trade
 * id, the buy-limit windows, and the session (start, time spent flipping). Immutable.
 * <p>
 * {@link #writeTo} only sets its own keys, so other keys of the file (the runtime's, a newer build's) survive a save.
 */
@Slf4j
@Value
@Builder(toBuilder = true)
public class SessionState
{
	public static final int VERSION = 1;
	static final String V = "lv";
	static final String SLOTS = "slots";
	static final String LIMITS = "limits";
	static final String SESSION_START = "sessionStart";
	static final String SESSION_MS = "sessionMs";
	/** The limits and session were seeded from the v1 file once (or there was nothing to seed). */
	static final String SEEDED = "seeded";
	/** When the tracker took this state (epoch ms; 0 = not known, written by an earlier build). */
	static final String SAVED_AT = "savedAt";

	public static final SessionState EMPTY = SessionState.builder().build();

	/** 8 entries, null for a slot with no known order. */
	@Builder.Default
	List<TrackedSlot> slots = emptySlots();
	/** itemId -> window (only windows that may still be running). */
	@Builder.Default
	Map<Integer, LimitWindow> limits = Collections.emptyMap();
	/** Epoch ms the session started (login after a reset, or "Reset session"); null = not started. */
	Long sessionStart;
	/** Time spent flipping (an offer active while logged in) during the session. */
	long sessionMs;
	boolean seeded;
	/** When the tracker took this state (epoch ms), 0 when not known: the newer of two copies wins. */
	long savedAt;

	public TrackedSlot slot(int i)
	{
		return i >= 0 && i < slots.size() ? slots.get(i) : null;
	}

	static List<TrackedSlot> emptySlots()
	{
		return Collections.unmodifiableList(new ArrayList<>(Collections.nCopies(8, (TrackedSlot) null)));
	}

	// ------------------------------------------------------------------ JSON

	/** Reads the tracker's keys of a {@code session.json}; anything unreadable is skipped (logged), never thrown. */
	public static SessionState read(JsonObject o)
	{
		if (o == null)
		{
			return EMPTY;
		}
		SessionStateBuilder b = SessionState.builder();
		List<TrackedSlot> slots = new ArrayList<>(Collections.nCopies(8, (TrackedSlot) null));
		try
		{
			JsonElement s = o.get(SLOTS);
			if (s != null && s.isJsonArray())
			{
				JsonArray arr = s.getAsJsonArray();
				for (int i = 0; i < Math.min(8, arr.size()); i++)
				{
					slots.set(i, slot(i, arr.get(i)));
				}
			}
		}
		catch (RuntimeException e)
		{
			log.warn("session.json: unreadable slots, starting without them", e);
			slots = new ArrayList<>(Collections.nCopies(8, (TrackedSlot) null));
		}
		b.slots(Collections.unmodifiableList(slots));
		Map<Integer, LimitWindow> limits = new TreeMap<>();
		try
		{
			JsonElement l = o.get(LIMITS);
			if (l != null && l.isJsonObject())
			{
				for (Map.Entry<String, JsonElement> e : l.getAsJsonObject().entrySet())
				{
					JsonArray w = e.getValue().getAsJsonArray();
					limits.put(Integer.parseInt(e.getKey()), new LimitWindow(w.get(0).getAsLong(), w.get(1).getAsLong()));
				}
			}
		}
		catch (RuntimeException e)
		{
			log.warn("session.json: unreadable limits, starting without them", e);
			limits.clear();
		}
		b.limits(Collections.unmodifiableMap(limits));
		try
		{
			if (o.has(SESSION_START) && !o.get(SESSION_START).isJsonNull())
			{
				b.sessionStart(o.get(SESSION_START).getAsLong());
			}
			if (o.has(SESSION_MS))
			{
				b.sessionMs(Math.max(0, o.get(SESSION_MS).getAsLong()));
			}
			b.seeded(o.has(SEEDED) && o.get(SEEDED).getAsBoolean());
			b.savedAt(o.has(SAVED_AT) ? o.get(SAVED_AT).getAsLong() : 0);
		}
		catch (RuntimeException e)
		{
			log.warn("session.json: unreadable session time, starting a new session", e);
		}
		return b.build();
	}

	private static TrackedSlot slot(int i, JsonElement e)
	{
		if (e == null || !e.isJsonObject())
		{
			return null;
		}
		JsonObject o = e.getAsJsonObject();
		try
		{
			return TrackedSlot.builder()
				.index(i)
				.id(o.get("id").getAsString())
				.itemId(o.get("item").getAsInt())
				.buy(o.get("buy").getAsBoolean())
				.totalQty(o.get("total").getAsLong())
				.listedPrice(o.has("price") ? o.get("price").getAsLong() : 0)
				.createdAt(o.has("createdAt") ? o.get("createdAt").getAsLong() : null)
				.firstSeenAt(o.has("seen") ? o.get("seen").getAsLong() : 0)
				.filledQty(o.has("filled") ? o.get("filled").getAsLong() : 0)
				.spent(o.has("spent") ? o.get("spent").getAsLong() : 0)
				.state(o.has("state") ? GrandExchangeOfferState.valueOf(o.get("state").getAsString())
					: (o.get("buy").getAsBoolean() ? GrandExchangeOfferState.BUYING : GrandExchangeOfferState.SELLING))
				.lastActivityAt(o.has("at") ? o.get("at").getAsLong() : null)
				.ticksToFirstFill(o.has("ttff") ? o.get("ttff").getAsInt() : null)
				.build();
		}
		catch (RuntimeException x)
		{
			log.warn("session.json: slot {} is unreadable, forgotten", i, x);
			return null;
		}
	}

	/** Sets this state's keys on {@code target} (a {@code session.json} tree); other keys are kept. */
	public void writeTo(JsonObject target)
	{
		target.addProperty(V, VERSION);
		JsonArray arr = new JsonArray();
		for (int i = 0; i < 8; i++)
		{
			TrackedSlot t = slot(i);
			if (t == null)
			{
				arr.add(com.google.gson.JsonNull.INSTANCE);
				continue;
			}
			JsonObject o = new JsonObject();
			o.addProperty("id", t.getId());
			o.addProperty("item", t.getItemId());
			o.addProperty("buy", t.isBuy());
			o.addProperty("total", t.getTotalQty());
			o.addProperty("price", t.getListedPrice());
			if (t.getCreatedAt() != null)
			{
				o.addProperty("createdAt", t.getCreatedAt());
			}
			o.addProperty("seen", t.getFirstSeenAt());
			o.addProperty("filled", t.getFilledQty());
			o.addProperty("spent", t.getSpent());
			o.addProperty("state", t.getState().name());
			if (t.getLastActivityAt() != null)
			{
				o.addProperty("at", t.getLastActivityAt());
			}
			if (t.getTicksToFirstFill() != null)
			{
				o.addProperty("ttff", t.getTicksToFirstFill());
			}
			arr.add(o);
		}
		target.add(SLOTS, arr);
		JsonObject l = new JsonObject();
		for (Map.Entry<Integer, LimitWindow> e : new TreeMap<>(limits).entrySet())
		{
			JsonArray w = new JsonArray();
			w.add(e.getValue().getUsed());
			w.add(e.getValue().getResetAt());
			l.add(String.valueOf(e.getKey()), w);
		}
		target.add(LIMITS, l);
		if (sessionStart != null)
		{
			target.addProperty(SESSION_START, sessionStart);
		}
		else
		{
			target.remove(SESSION_START);
		}
		target.addProperty(SESSION_MS, sessionMs);
		target.addProperty(SEEDED, seeded);
		target.addProperty(SAVED_AT, savedAt);
	}

	/**
	 * Of an account's two copies (one kept in memory while it couldn't be written, one in its file, maybe written by
	 * another client since), the one taken last; a tie (or an unknown time) keeps {@code this}.
	 */
	public SessionState newerOf(SessionState other)
	{
		return other != null && other.savedAt > savedAt ? other : this;
	}

	public JsonObject toJson()
	{
		JsonObject o = new JsonObject();
		writeTo(o);
		return o;
	}

	/**
	 * The v1 file's limits and session, applied once to an account's session (the first load after the upgrade):
	 * what this state already has wins, and the result is marked seeded.
	 */
	public SessionState seededFrom(SessionState v1)
	{
		if (seeded)
		{
			return this;
		}
		SessionStateBuilder b = toBuilder().seeded(true);
		if (v1 == null)
		{
			return b.build();
		}
		Map<Integer, LimitWindow> merged = new TreeMap<>(v1.getLimits());
		merged.putAll(limits);
		b.limits(Collections.unmodifiableMap(merged));
		if (sessionStart == null && v1.getSessionStart() != null)
		{
			b.sessionStart(v1.getSessionStart()).sessionMs(Math.max(sessionMs, v1.getSessionMs()));
		}
		return b.build();
	}
}
