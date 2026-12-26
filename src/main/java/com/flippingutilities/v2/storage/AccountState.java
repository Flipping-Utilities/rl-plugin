package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.Schema;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code account.json}: the small, whole-file state of one account (tmp + fsync + atomic replace, previous copy kept
 * as {@code account.json.bak}). Backed by a JSON object, so keys written by other workstreams or newer versions are
 * kept. Typed accessors cover the storage keys; other workstreams get their own section ({@link #section}).
 *
 * <pre>
 * {"v":1, "ac":"&lt;hash&gt;", "cr":ms,
 *  "acct":{"k":"acct",...},              current account record (also journaled when it changes)
 *  "sealedThrough":"2026-10",            last sealed month
 *  "migration":{"state":"converted|confirmed", "convertedAt":ms, "confirmedAt":ms, ...},
 *  "v1":{"file":"Zezima.json", "size":n, "mtime":ms, "sha256":"..", "writtenAt":ms, "importedAt":ms},
 *  "health":{...}, "session":{...}, "sync":{...}}
 * </pre>
 */
public final class AccountState
{
	public static final String MIGRATION_CONVERTED = "converted";
	public static final String MIGRATION_CONFIRMED = "confirmed";

	private final JsonObject json;

	public AccountState(JsonObject json)
	{
		this.json = json;
	}

	public static AccountState fresh(String accountHash, long now)
	{
		return fresh(accountHash, now, Schema.VERSION);
	}

	public static AccountState fresh(String accountHash, long now, int schema)
	{
		JsonObject o = new JsonObject();
		o.addProperty("v", schema);
		o.addProperty("ac", accountHash);
		o.addProperty("cr", now);
		return new AccountState(o);
	}

	@SuppressWarnings("deprecation")
	public static AccountState parse(byte[] data)
	{
		JsonElement e = new JsonParser().parse(new String(data, StandardCharsets.UTF_8));
		if (!e.isJsonObject())
		{
			throw new IllegalArgumentException("account.json isn't an object");
		}
		return new AccountState(e.getAsJsonObject());
	}

	public byte[] toBytes()
	{
		return json.toString().getBytes(StandardCharsets.UTF_8);
	}

	public JsonObject json()
	{
		return json;
	}

	/**
	 * The schema the account was last written with. Every build wrote {@code v}, so a state without it is treated as the
	 * oldest schema (1): the lease holder stamps its own before appending, and nothing older can be mistaken for
	 * current. A {@code v} that isn't a number can only come from something this build doesn't know: newest, so the
	 * store opens read-only rather than write over it.
	 */
	public int version()
	{
		if (!json.has("v") || json.get("v").isJsonNull())
		{
			return 1;
		}
		try
		{
			return json.get("v").getAsInt();
		}
		catch (RuntimeException e)
		{
			return Integer.MAX_VALUE;
		}
	}

	public String accountHash()
	{
		return str(json, "ac");
	}

	public AccountRecord account()
	{
		if (!json.has("acct") || !json.get("acct").isJsonObject())
		{
			return null;
		}
		LedgerRecord r = RecordCodec.fromJson(json.getAsJsonObject("acct"));
		return r instanceof AccountRecord ? (AccountRecord) r : null;
	}

	public void setAccount(AccountRecord r)
	{
		json.add("acct", RecordCodec.toJson(r));
	}

	public String sealedThrough()
	{
		return str(json, "sealedThrough");
	}

	public void setSealedThrough(String month)
	{
		json.addProperty("sealedThrough", month);
	}

	/** {@code migration} key: the 1.x file this account took over ({@code runtime.Claims}). */
	public static final String CLAIM = "claim";

	/** What this account took over, or null. */
	public JsonObject claim()
	{
		JsonObject m = json.has("migration") && json.get("migration").isJsonObject() ? json.getAsJsonObject("migration") : null;
		return m != null && m.has(CLAIM) && m.get(CLAIM).isJsonObject() ? m.getAsJsonObject(CLAIM) : null;
	}

	/** {@code migration} key: the 1.x files this account took over and gave back since, the last one last ({@code runtime.GivenBack}). */
	public static final String GAVE_BACK = "gaveBack";

	/** Never null: what is added to it is saved with the state. */
	public JsonArray gaveBack()
	{
		JsonObject m = section("migration");
		if (!m.has(GAVE_BACK) || !m.get(GAVE_BACK).isJsonArray())
		{
			return new JsonArray();
		}
		return m.getAsJsonArray(GAVE_BACK);
	}

	public void setGaveBack(JsonArray files)
	{
		section("migration").remove(GAVE_BACK);
		if (files != null && files.size() > 0)
		{
			section("migration").add(GAVE_BACK, files);
		}
	}

	/**
	 * The 1.x files under another name whose trades were imported into this account ({@code V1Sync.importOnce}): {@code {"<file>": {size,
	 * mtime, ...}}}, as each was then. They are its files, and offered to nobody.
	 */
	public static final String IMPORTS = "imports";

	/** Every 1.x file under another name than the account's own that is in this account, with its size and time then. */
	public Map<String, JsonObject> tookIn()
	{
		Map<String, JsonObject> out = new LinkedHashMap<>();
		if (json.has(IMPORTS) && json.get(IMPORTS).isJsonObject())
		{
			json.getAsJsonObject(IMPORTS).entrySet().forEach(e -> out.put(e.getKey(), e.getValue().getAsJsonObject()));
		}
		JsonObject claim = claim();
		if (claim != null)
		{
			out.put(claim.get("file").getAsString(), claim);
		}
		return out;
	}

	/**
	 * The files that were imported since this state are still the account's, but their trades aren't in it. So each is kept without its
	 * size and time, as if 1.x had saved it again: it is looked at, and imported.
	 */
	public void keepImports(AccountState now)
	{
		if (now == null || !now.json.has(IMPORTS))
		{
			return;
		}
		JsonObject mine = section(IMPORTS);
		for (Map.Entry<String, JsonElement> e : now.json.getAsJsonObject(IMPORTS).entrySet())
		{
			if (!mine.has(e.getKey()))
			{
				JsonObject o = e.getValue().getAsJsonObject().deepCopy();
				o.remove("size");
				o.remove("mtime");
				mine.add(e.getKey(), o);
			}
		}
	}

	/**
	 * {@code migration} key of an account whose 1.x file is its own by RuneLite's list of characters only: a few of the file's trades,
	 * {@code {"<id>": item}}.
	 */
	public static final String BY_NAME = "byName";
	/** {@code migration} key: the 1.x file it was made of said that it is this account's. */
	public static final String NAMED = "named";
	/**
	 * {@code migration} key: the name of the 1.x file it was made of, and the names 1.x wrote to the items in it, in lower case. 1.x writes
	 * the account's name to an item once, when it first sees it, so in a copy of another account's file they are still that one's:
	 * {@code {"file": "alt", "names": ["main"]}}.
	 */
	public static final String RECORDED_AS = "recordedAs";
	/** {@code migration} key beside {@link #BY_NAME}: true, no other account has these trades. Or {@link #OTHERS_TOO}, {@link #KEPT_ON}. */
	public static final String OWN = "own";
	/** Another account has them, so this one was switched off. */
	public static final String OTHERS_TOO = "othersToo";
	/** Another account has them, and the player switched this one on: what is only its own goes to osrs.cloud. */
	public static final String KEPT_ON = "keptOn";

	/** Of {@link #OWN}: null, "true" or one of the others. */
	public String own()
	{
		JsonObject m = section("migration");
		return m.has(OWN) ? m.get(OWN).getAsString() : null;
	}

	/** Restored, the account has its file by name only as before, and whether that is right is asked again. */
	public void keepByName(AccountState now)
	{
		JsonObject m = section("migration");
		JsonObject was = now == null ? new JsonObject() : now.section("migration");
		if (was.has(BY_NAME))
		{
			m.add(BY_NAME, was.get(BY_NAME).deepCopy());
		}
		for (String key : new String[]{NAMED, RECORDED_AS})
		{
			m.remove(key);
			if (was.has(key))
			{
				m.add(key, was.get(key).deepCopy());
			}
		}
		m.remove(OWN);
	}

	/**
	 * Whatever this state is of, the account has taken over what it has now, and given back what it has: a restore changes the history,
	 * not whose file it is.
	 */
	public void keepClaim(AccountState now)
	{
		section("migration").remove(CLAIM);
		setGaveBack(now == null ? null : now.gaveBack().deepCopy());
		if (now == null || now.claim() == null)
		{
			return;
		}
		section("migration").add(CLAIM, now.claim().deepCopy());
		if (v1() == null && now.v1() != null)
		{
			json.add("v1", now.v1().deepCopy());
		}
	}

	/** A named section owned by another workstream (created empty when missing). */
	public JsonObject section(String name)
	{
		if (!json.has(name) || !json.get(name).isJsonObject())
		{
			json.add(name, new JsonObject());
		}
		return json.getAsJsonObject(name);
	}

	public String migrationState()
	{
		return json.has("migration") ? str(json.getAsJsonObject("migration"), "state") : null;
	}

	public boolean isMigrationConfirmed()
	{
		return MIGRATION_CONFIRMED.equals(migrationState());
	}

	public JsonObject v1()
	{
		return json.has("v1") && json.get("v1").isJsonObject() ? json.getAsJsonObject("v1") : null;
	}

	static String str(JsonObject o, String k)
	{
		return o != null && o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : null;
	}

	static long lng(JsonObject o, String k, long missing)
	{
		return o != null && o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsLong() : missing;
	}
}
