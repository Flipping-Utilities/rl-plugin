package com.flippingutilities.v2.storage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import lombok.Value;
import net.runelite.client.util.Filepath;

/**
 * Folders beside an account's own that hold what it had before: {@code <hash>.<why>-<ms>[-n]}. Their names give the order in which they
 * were made, also when the PC's clock was set back in between: after a crash the last one is the history to put back.
 */
public final class Asides
{
	/** While the account is rebuilt; it goes once a backup of it was read back in full. */
	public static final String REBUILD = "rebuild";
	/** Stays for a while. */
	public static final String RESTORE = "before-restore";
	/** From before the account took over a 1.x file: stays as long as it has that. */
	public static final String CLAIM = "before-claim";
	/** From before the account gave that file back: stays for a while, like {@link #RESTORE}. */
	public static final String UNCLAIM = "before-unclaim";
	/** What a rebuild or a restore made that didn't finish: nothing opens it again. */
	public static final String FAILED = "failed";

	private static final Pattern NAME = Pattern.compile("([A-Za-z0-9_-]{1,64})\\.(rebuild|before-restore|before-claim|before-unclaim|failed)-(\\d{1,18})(?:-(\\d{1,9}))?");
	private static final Comparator<Aside> ORDER = Comparator.comparingLong(Aside::getAt).thenComparingLong(Aside::getN);

	private Asides()
	{
	}

	@Value
	public static class Aside
	{
		Filepath dir;
		String hash;
		String why;
		long at;
		/** 1, or its number among those with this time. */
		long n;

		public boolean is(String reason)
		{
			return why.equals(reason);
		}
	}

	/** The histories set aside, the last one last. A failed one isn't. {@code hash} null: of every account. */
	public static List<Aside> of(Filepath accountsDir, String hash) throws IOException
	{
		List<Aside> out = all(accountsDir, hash);
		out.removeIf(a -> a.is(FAILED));
		return out;
	}

	private static List<Aside> all(Filepath accountsDir, String hash) throws IOException
	{
		List<Aside> out = new ArrayList<>();
		try (Stream<Filepath> files = Dirs.listing(accountsDir))
		{
			files.forEach(f ->
			{
				Matcher m = NAME.matcher(f.getFileName());
				if (m.matches() && (hash == null || hash.equals(m.group(1))) && f.isDirectory())
				{
					out.add(new Aside(f, m.group(1), m.group(2), Long.parseLong(m.group(3)), m.group(4) == null ? 1 : Long.parseLong(m.group(4))));
				}
			});
		}
		out.sort(ORDER);
		return out;
	}

	/** Where an account's folder goes now: a name that comes after all it has, whatever the clock says. */
	public static Filepath next(Filepath accountsDir, String hash, String why, long now) throws IOException
	{
		List<Aside> all = all(accountsDir, hash);
		Aside last = all.isEmpty() ? null : all.get(all.size() - 1);
		String at = last == null || last.at < now ? String.valueOf(now) : last.at + "-" + (last.n + 1);
		return accountsDir.joinSegment(hash + "." + why + "-" + at);
	}
}
