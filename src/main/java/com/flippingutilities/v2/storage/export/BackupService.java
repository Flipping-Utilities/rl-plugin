package com.flippingutilities.v2.storage.export;

import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.Asides;
import com.flippingutilities.v2.storage.JournalBuilder;
import com.flippingutilities.v2.storage.Months;
import com.flippingutilities.v2.storage.ProfileStore;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Full-fidelity backup of accounts as one JSONL stream, and its restore.
 *
 * <p>Format (one line each; control lines are JSON objects whose first key is {@code "@backup"}, which no journal line
 * starts with):</p>
 * <pre>
 * {"@backup":"start","v":1,"app":"2.0.0","at":&lt;ms&gt;}
 * {"@backup":"account","ac":"&lt;hash&gt;","state":{account.json}}
 * {"@backup":"month","ac":"&lt;hash&gt;","m":"2026-01"}
 * &lt;every line of that month, verbatim: header, records, unknown kinds, unreadable lines&gt;
 * {"@backup":"profile"}
 * &lt;every line of accounts/profile.jsonl, verbatim&gt;
 * {"@backup":"end","lines":&lt;journal lines&gt;,"months":{"&lt;hash&gt;/2026-01":n,…}}
 * </pre>
 * Derived files (the index, lots, totals, slots.json) aren't backed up: they are rebuilt. Compress the stream if wanted.
 *
 * <p>Restore checks the whole stream first (the end line and every month's count must match: a truncated backup is
 * refused), then rebuilds each account with {@link JournalBuilder} (lines in their original order, older months sealed)
 * and swaps it in. A folder it replaces is kept aside as {@code accounts/<hash>.before-restore-<ms>}. The restored
 * account re-links its v1 file from scratch (what 1.x saved is re-imported, no deletions inferred; the file stays
 * frozen).</p>
 */
@Slf4j
public final class BackupService
{
	public static final int VERSION = 1;
	private static final String CONTROL = "{\"@backup\":";

	private BackupService()
	{
	}

	/** What a backup or restore covered. */
	public static final class Summary
	{
		public final List<String> accounts = new ArrayList<>();
		public final Map<String, Integer> months = new LinkedHashMap<>();
		/** Per month, a hash over its lines in order (filled by {@link #inspect}). */
		public final Map<String, Long> hashes = new LinkedHashMap<>();
		/** Accounts that had taken over a 1.x file by then → that file (filled by {@link #inspect}). */
		public final Map<String, String> claims = new LinkedHashMap<>();
		public long lines;
		public long profileLines;
		/** When the backup was written (its start line), 0 if unknown. */
		public long backedUpAt;
		/** Accounts replaced by a restore → the folder their previous data was moved to. */
		public final Map<String, String> keptAside = new LinkedHashMap<>();
		/** The backup taken of what a restore replaced; null without one. */
		public Filepath before;
	}

	/**
	 * Writes a backup of the given accounts (all when null) and the profile journal.
	 */
	public static Summary backup(ProfileStore profile, List<String> accounts, OutputStream out) throws IOException
	{
		Summary sum = new Summary();
		Writer w = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8), 1 << 16);
		JsonObject start = control("start");
		start.addProperty("v", VERSION);
		start.addProperty("app", profile.options().getApp());
		start.addProperty("at", profile.options().now());
		line(w, start.toString());
		for (String hash : accounts == null ? profile.accounts() : accounts)
		{
			AccountStore s = profile.account(hash);
			JsonObject acc = control("account");
			acc.addProperty("ac", hash);
			acc.add("state", s.state().json().deepCopy());
			line(w, acc.toString());
			sum.accounts.add(hash);
			for (YearMonth m : s.months())
			{
				JsonObject mo = control("month");
				mo.addProperty("ac", hash);
				mo.addProperty("m", m.toString());
				line(w, mo.toString());
				int[] n = {0};
				s.scanMonthRaw(m, (e, text) ->
				{
					line(w, text);
					n[0]++;
				});
				sum.months.put(hash + "/" + m, n[0]);
				sum.lines += n[0];
			}
		}
		line(w, control("profile").toString());
		long[] p = {0};
		profile.readProfileLines(text ->
		{
			line(w, text);
			p[0]++;
		});
		sum.profileLines = p[0];
		JsonObject end = control("end");
		end.addProperty("lines", sum.lines);
		end.addProperty("profileLines", sum.profileLines);
		JsonObject months = new JsonObject();
		sum.months.forEach(months::addProperty);
		end.add("months", months);
		line(w, end.toString());
		w.flush();
		return sum;
	}

	private static JsonObject control(String type)
	{
		JsonObject o = new JsonObject();
		o.addProperty("@backup", type);
		return o;
	}

	private static void line(Writer w, String text) throws IOException
	{
		w.write(text);
		w.write('\n');
	}

	// ------------------------------------------------------------------ restore

	/** A parsed account section. */
	private static final class Section
	{
		String hash;
		JsonObject state;
		final Map<YearMonth, Integer> counts = new LinkedHashMap<>();
		final Map<YearMonth, Long> hashes = new LinkedHashMap<>();
	}

	/**
	 * Restores every account of a backup (or only {@code only}, when not null). The stream is read twice through
	 * {@code source}: once to verify it, once to rebuild.
	 */
	@SuppressWarnings("deprecation")
	public static Summary restore(ProfileStore profile, StreamSource source, Set<String> only) throws IOException
	{
		return restore(profile, source, only, (state, to) -> { });
	}

	/** What an account's new folder gets besides what the backup has, written with it. */
	public interface Besides
	{
		void add(AccountState state, JournalBuilder to) throws IOException;
	}

	public static Summary restore(ProfileStore profile, StreamSource source, Set<String> only, Besides besides) throws IOException
	{
		Map<String, Section> sections = verify(source, new Summary());
		return rebuild(profile, source, only, sections, besides);
	}

	/**
	 * Reads and checks a whole backup without changing anything (the restore preview): the accounts it holds, their
	 * months and line counts, and when it was written. Throws when it isn't a complete backup.
	 */
	public static Summary inspect(StreamSource source) throws IOException
	{
		Summary sum = new Summary();
		verify(source, sum);
		return sum;
	}

	/**
	 * True when a backup, read back in full, holds every journal line of an account's folder, month by month: the folder
	 * (one set aside by a rebuild or a restore) is a second copy then. A folder that can't be read completely is never
	 * "held": its damaged bytes are only there.
	 */
	public static boolean holds(StreamSource backup, AccountStore folder, String hash) throws IOException
	{
		Summary b = inspect(backup);
		// the counters are cumulative over the account's life: only what this read finds matters
		long damage = folder.health().corruptionEvents();
		for (YearMonth m : folder.months())
		{
			long[] h = {0};
			int[] n = {0};
			folder.scanMonthRaw(m, (e, text) ->
			{
				h[0] = hash(h[0], text);
				n[0]++;
			});
			String key = hash + "/" + m;
			if (b.months.getOrDefault(key, -1) != n[0] || b.hashes.get(key) != h[0])
			{
				return false;
			}
		}
		return b.accounts.contains(hash) && folder.health().corruptionEvents() == damage;
	}

	/** 64-bit FNV-1a over a line's characters, chained line after line. */
	private static long hash(long seed, String line)
	{
		long h = seed ^ 0xcbf29ce484222325L;
		for (int i = 0; i < line.length(); i++)
		{
			h = (h ^ line.charAt(i)) * 0x100000001b3L;
		}
		return (h ^ '\n') * 0x100000001b3L;
	}

	/** Pass 1 of a restore: the whole stream is checked (counts filled into {@code sum}). */
	@SuppressWarnings("deprecation")
	private static Map<String, Section> verify(StreamSource source, Summary sum) throws IOException
	{
		Map<String, Section> sections = new LinkedHashMap<>();
		JsonObject end = null;
		long lines = 0;
		long profileLines = 0;
		try (BufferedReader r = reader(source))
		{
			String l = r.readLine();
			if (l == null || !l.startsWith(CONTROL) || !"start".equals(type(l)))
			{
				throw new IOException("not a Flipping Utilities backup");
			}
			JsonObject start = new JsonParser().parse(l).getAsJsonObject();
			if (start.get("v").getAsInt() > VERSION)
			{
				throw new IOException("backup written by a newer version (format " + start.get("v") + ")");
			}
			sum.backedUpAt = start.has("at") ? start.get("at").getAsLong() : 0;
			Section cur = null;
			YearMonth month = null;
			boolean inProfile = false;
			while ((l = r.readLine()) != null)
			{
				if (end != null)
				{
					throw new IOException("data after the end of the backup");
				}
				if (l.startsWith(CONTROL))
				{
					String t = type(l);
					JsonObject o = new JsonParser().parse(l).getAsJsonObject();
					switch (t)
					{
						case "account":
							cur = new Section();
							cur.hash = o.get("ac").getAsString();
							cur.state = o.getAsJsonObject("state");
							if (sections.put(cur.hash, cur) != null)
							{
								throw new IOException("account " + cur.hash + " twice in the backup");
							}
							month = null;
							inProfile = false;
							continue;
						case "month":
							if (cur == null || !cur.hash.equals(o.get("ac").getAsString()))
							{
								throw new IOException("month outside its account");
							}
							month = YearMonth.parse(o.get("m").getAsString());
							cur.counts.put(month, 0);
							cur.hashes.put(month, 0L);
							continue;
						case "profile":
							inProfile = true;
							month = null;
							continue;
						case "end":
							end = o;
							continue;
						default:
							throw new IOException("unknown backup line " + t);
					}
				}
				if (inProfile)
				{
					profileLines++;
				}
				else if (month != null)
				{
					cur.counts.merge(month, 1, Integer::sum);
					cur.hashes.put(month, hash(cur.hashes.get(month), l));
					lines++;
				}
				else
				{
					throw new IOException("journal line outside a month");
				}
			}
		}
		if (end == null)
		{
			throw new IOException("the backup is incomplete (no end line)");
		}
		if (end.get("lines").getAsLong() != lines || end.get("profileLines").getAsLong() != profileLines)
		{
			throw new IOException("the backup is damaged (line counts differ)");
		}
		JsonObject expected = end.getAsJsonObject("months");
		for (Section s : sections.values())
		{
			for (Map.Entry<YearMonth, Integer> c : s.counts.entrySet())
			{
				String key = s.hash + "/" + c.getKey();
				if (!expected.has(key) || expected.get(key).getAsInt() != c.getValue())
				{
					throw new IOException("the backup is damaged (" + key + ")");
				}
				sum.months.put(key, c.getValue());
				sum.hashes.put(key, s.hashes.get(c.getKey()));
			}
			sum.accounts.add(s.hash);
			JsonObject claim = AccountState.parse(s.state.toString().getBytes(StandardCharsets.UTF_8)).claim();
			if (claim != null)
			{
				sum.claims.put(s.hash, claim.get("file").getAsString());
			}
		}
		sum.lines = lines;
		sum.profileLines = profileLines;
		return sections;
	}

	/** Pass 2 of a restore: each account is rebuilt from the verified stream and swapped in. */
	@SuppressWarnings("deprecation")
	private static Summary rebuild(ProfileStore profile, StreamSource source, Set<String> only,
		Map<String, Section> sections, Besides besides) throws IOException
	{
		Summary sum = new Summary();
		Map<String, JournalBuilder> builders = new LinkedHashMap<>();
		Set<String> profileText = new LinkedHashSet<>();
		try
		{
			try (BufferedReader r = reader(source))
			{
				r.readLine();
				String l;
				JournalBuilder cur = null;
				YearMonth month = null;
				boolean inProfile = false;
				long seq = 0;
				while ((l = r.readLine()) != null)
				{
					if (l.startsWith(CONTROL))
					{
						JsonObject o = new JsonParser().parse(l).getAsJsonObject();
						String t = o.get("@backup").getAsString();
						if ("account".equals(t))
						{
							String hash = o.get("ac").getAsString();
							cur = only == null || only.contains(hash) ? new JournalBuilder(profile.accountsDir(), hash,
								profile.options(), false) : null;
							if (cur != null)
							{
								cur.setMirrorAtEnd(false);
								builders.put(hash, cur);
							}
							month = null;
							inProfile = false;
						}
						else if ("month".equals(t))
						{
							month = YearMonth.parse(o.get("m").getAsString());
						}
						else if ("profile".equals(t))
						{
							inProfile = true;
						}
						continue;
					}
					if (inProfile)
					{
						profileText.add(l);
					}
					else if (cur != null)
					{
						// one sort key per line keeps the original order exactly
						cur.addLine(month, seq++, l);
						sum.lines++;
					}
				}
			}
			for (Map.Entry<String, JournalBuilder> b : builders.entrySet())
			{
				String hash = b.getKey();
				Section sec = sections.get(hash);
				AccountState state = AccountState.parse(sec.state.toString().getBytes(StandardCharsets.UTF_8));
				AccountState now = profile.accountsDir().joinSegment(hash).exists() ? profile.account(hash).state() : null;
				state.keepClaim(now);
				state.keepImports(now);
				state.keepByName(now);
				relinkV1(state, currentLink(profile, hash));
				com.flippingutilities.v2.storage.JournalLedgerStore.forgetPull(state); // these are older lines
				besides.add(state, b.getValue());
				String[] aside = {null};
				try
				{
					// the old folder moves aside only once the new one is completely written
					b.getValue().finish(state, sealBefore(profile),
						() -> aside[0] = moveAside(profile, hash));
				}
				catch (IOException | RuntimeException e)
				{
					if (aside[0] != null)
					{
						com.flippingutilities.v2.storage.Dirs.putBack(profile.accountsDir().joinSegment(aside[0]),
							profile.accountsDir().joinSegment(hash));
					}
					throw e;
				}
				if (aside[0] != null)
				{
					sum.keptAside.put(hash, aside[0]);
				}
				sum.accounts.add(hash);
				sec.counts.forEach((m, n) -> sum.months.put(hash + "/" + m, n));
			}
		}
		finally
		{
			for (JournalBuilder b : builders.values())
			{
				b.close();
			}
		}
		sum.profileLines = profile.mergeProfileLines(new ArrayList<>(profileText));
		log.info("restored {} accounts ({} lines) from a backup", sum.accounts.size(), sum.lines);
		return sum;
	}

	/** Months the store itself would have sealed by now (sealDue's rule). */
	private static YearMonth sealBefore(ProfileStore profile)
	{
		return Months.of(profile.options().now() - profile.options().getSealGraceMs());
	}

	/** The restored journal's positions may differ from the old one: the v1 link starts over (no deletions). */
	private static void relinkV1(AccountState state, String file)
	{
		JsonObject v1 = state.v1();
		if (v1 != null)
		{
			if (file != null)
			{
				v1.addProperty("file", file); // the account's name can have changed since the backup, and be another one's now
			}
			v1.addProperty("size", -1L);
			v1.addProperty("mtime", -1L);
			v1.addProperty("sha256", "");
			v1.addProperty("mirroredPos", 0L);
			v1.remove("mirrored");
		}
	}

	/** The 1.x file the account is linked to now, or null. */
	private static String currentLink(ProfileStore profile, String hash) throws IOException
	{
		if (!profile.accountsDir().joinSegment(hash).exists())
		{
			return null;
		}
		JsonObject v1 = profile.account(hash).state().v1();
		return v1 == null || !v1.has("file") ? null : v1.get("file").getAsString();
	}

	/** Moves an existing account folder aside (closing it first). Refuses when another client holds it. */
	private static String moveAside(ProfileStore profile, String hash) throws IOException
	{
		Filepath dir = profile.accountsDir().joinSegment(hash);
		if (!dir.exists())
		{
			return null;
		}
		AccountStore s = profile.account(hash);
		if (!s.holdsLease() && !s.tryAcquireLease())
		{
			throw new IOException("account " + hash + " is open in another client; close it before restoring");
		}
		profile.closeAccount(hash);
		Filepath aside = Asides.next(profile.accountsDir(), hash, Asides.RESTORE, profile.options().now());
		com.flippingutilities.v2.storage.Dirs.move(dir, aside);
		return aside.getFileName();
	}

	private static String type(String controlLine)
	{
		int q = controlLine.indexOf('"', CONTROL.length());
		int q2 = controlLine.indexOf('"', q + 1);
		return q < 0 || q2 < 0 ? "" : controlLine.substring(q + 1, q2);
	}

	private static BufferedReader reader(StreamSource source) throws IOException
	{
		return new BufferedReader(new InputStreamReader(source.open(), StandardCharsets.UTF_8), 1 << 16);
	}

	/** Re-openable input (restore reads the stream twice). */
	public interface StreamSource
	{
		InputStream open() throws IOException;
	}
}
