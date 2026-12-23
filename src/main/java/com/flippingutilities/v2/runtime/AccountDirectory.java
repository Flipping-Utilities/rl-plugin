package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.AccountRef;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The accounts of the loaded game folder as 2.0 knows them: every account open in the runtime, every 1.x file being
 * (or waiting to be) upgraded, and the logged-in one. Replaces the 1.x {@code AccountData} lookups of the surfaces
 * (sidebar account picker, Data screen, Unresolved names).
 * <p>
 * Keyed by account hash; a 1.x file that never recorded its account (it waits for the account's login) is listed under
 * its name with a note. Former names come from the accounts' records, read on the ledger thread in the background: the
 * first call after a change may show none yet.
 * <p>
 * Threading: any thread, never blocks (reads the runtime's published status map).
 */
public final class AccountDirectory
{
	/** Note of an account whose 1.x file waits for its login to be upgraded. */
	static String waits(MigrationStatus s)
	{
		MigrationStatus.Found f = s.getFound();
		return "Its 1.x history is safe" + (f == null || f.getOffers() == 0 ? "" : " (" + UiFormat.plural(f.getOffers(), "offer", "offers") + ")")
			+ ". Log in to load it";
	}

	private final Supplier<V2Runtime> runtimes;
	private volatile Map<String, List<String>> history = Collections.emptyMap();
	private volatile long historyVersion = -1;
	private volatile V2Runtime historyOf;
	private final AtomicBoolean reading = new AtomicBoolean();

	public AccountDirectory(Supplier<V2Runtime> runtimes)
	{
		this.runtimes = runtimes;
	}

	/** The accounts, logged-in first then by name. Empty while 2.0 isn't running. */
	public List<AccountRef> accounts()
	{
		V2Runtime r = runtimes.get();
		if (r == null)
		{
			return Collections.emptyList();
		}
		Map<String, List<String>> names = names(r);
		String loggedIn = r.loggedIn();
		Map<String, AccountRef> byId = new LinkedHashMap<>();
		for (MigrationStatus s : r.statuses().values())
		{
			String hash = s.getAccountHash();
			String id = hash != null ? hash : s.getDisplayName();
			if (id == null || byId.containsKey(id))
			{
				continue;
			}
			List<String> all = hash == null ? null : names.get(hash);
			String name = s.getDisplayName() != null ? s.getDisplayName()
				: all != null && !all.isEmpty() ? all.get(all.size() - 1) : id;
			byId.put(id, new AccountRef(id, name, former(all, name), hash != null ? hash.equals(loggedIn) : name.equalsIgnoreCase(r.loggedInName()),
				hash == null ? waits(s) : null));
		}
		for (Map.Entry<String, List<String>> e : names.entrySet())
		{
			// an account opened here without a status (sync v2 brought its history)
			if (!byId.containsKey(e.getKey()) && !e.getValue().isEmpty())
			{
				String name = e.getValue().get(e.getValue().size() - 1);
				byId.put(e.getKey(), new AccountRef(e.getKey(), name, former(e.getValue(), name), e.getKey().equals(loggedIn)));
			}
		}
		List<AccountRef> out = new ArrayList<>(byId.values());
		out.sort(Comparator.comparing(AccountRef::isLoggedIn).reversed()
			.thenComparing(a -> a.getDisplayName().toLowerCase(Locale.ROOT)));
		return out;
	}

	/** The current name of an account (hash or name), or {@code id} itself when unknown. */
	public String displayName(String id)
	{
		for (AccountRef a : accounts())
		{
			if (a.getId().equals(id))
			{
				return a.getDisplayName();
			}
		}
		return id;
	}

	/**
	 * The hash of an account known under {@code nameOrId} (its hash, current name or a former name, any case), or
	 * null when it has none (unknown, or a 1.x file still waiting for its login). Names change hands: the account that has
	 * the name now comes before one that had it. Two can still seem to have it (one renamed and not logged in since), so
	 * pass the hash where there is one.
	 */
	public String hashOf(String nameOrId)
	{
		if (nameOrId == null)
		{
			return null;
		}
		V2Runtime r = runtimes.get();
		List<AccountRef> known = new ArrayList<>(accounts());
		known.removeIf(a -> a.getNote() != null); // no hash yet
		return Stream.<Predicate<AccountRef>>of(a -> a.getId().equals(nameOrId), a -> nameOrId.equalsIgnoreCase(a.getDisplayName()),
			a -> a.getFormerNames().stream().anyMatch(nameOrId::equalsIgnoreCase))
			.flatMap(is -> known.stream().filter(is)).map(AccountRef::getId).findFirst()
			.orElseGet(() -> r == null ? null : r.upgradedHashOf(nameOrId));
	}

	/** The upgrade status of an account (hash, or name of a file waiting for its login), or null. */
	public MigrationStatus status(String id)
	{
		V2Runtime r = runtimes.get();
		return r == null ? null : r.statusOf(id);
	}

	private static List<String> former(List<String> all, String current)
	{
		if (all == null || all.isEmpty())
		{
			return Collections.emptyList();
		}
		List<String> out = new ArrayList<>();
		for (int i = all.size() - 1; i >= 0; i--)
		{
			String n = all.get(i);
			if (!n.equalsIgnoreCase(current) && !out.contains(n))
			{
				out.add(n);
			}
		}
		return out;
	}

	/** The accounts' name histories as last read; a read is started when the runtime changed since. */
	private Map<String, List<String>> names(V2Runtime r)
	{
		long v = r.version();
		if ((historyOf != r || historyVersion != v) && reading.compareAndSet(false, true))
		{
			try
			{
				r.read(r::nameHistory).whenComplete((m, e) ->
				{
					if (m != null)
					{
						history = m;
						historyOf = r;
						historyVersion = v;
					}
					reading.set(false);
				});
			}
			catch (RuntimeException e)
			{
				reading.set(false);
			}
		}
		return historyOf == r ? history : Collections.emptyMap();
	}
}
