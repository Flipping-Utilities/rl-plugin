package com.flippingutilities.v2.storage;

import java.io.IOException;
import java.nio.file.CopyOption;
import java.util.Iterator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Folder moves of whole accounts (conversion swap-in, the post-conversion {@link Repartition}) and the recovery of
 * what an interrupted one leaves in {@code accounts/} (review recheck N3).
 * <p>
 * On Windows a folder can't be renamed while any process holds a file in it open: an antivirus scanning the files
 * just written is enough. Those holds are short, so a move is retried for {@link #retryMs} before it fails.
 */
@Slf4j
public final class Dirs
{
	/** How long a refused folder move is retried (tests shorten it). */
	static volatile long retryMs = 2000;
	/** Tests only: a move to a folder it accepts is refused, the way a held file refuses it on Windows. */
	static volatile java.util.function.BiPredicate<Filepath, Filepath> refuse;
	private static final long STEP_MS = 100;
	private static final Pattern LEFTOVER = Pattern.compile("([A-Za-z0-9_-]{1,64})\\.(repartitioned|building)-(\\d+)");

	private Dirs()
	{
	}

	/**
	 * What {@code dir.walk(1)} lists (the folder itself first), read in full. On Linux the walk reads each entry's
	 * attributes after listing it, and an entry another writer renamed meanwhile (an {@code AtomicFiles} temp file, or
	 * a pending file a client folded) throws {@code NoSuchFileException} out of the stream: every listing of a folder
	 * other clients write in could fail at random. Such a listing is read again; a missing folder still throws.
	 */
	public static Stream<Filepath> listing(Filepath dir) throws IOException
	{
		for (int attempt = 1; ; attempt++)
		{
			try (Stream<Filepath> s = dir.walk(1))
			{
				return s.collect(java.util.stream.Collectors.toList()).stream();
			}
			catch (java.io.UncheckedIOException e)
			{
				if (!(e.getCause() instanceof java.nio.file.NoSuchFileException) || attempt >= LISTING_ATTEMPTS)
				{
					throw e;
				}
			}
		}
	}

	/** Each retry needs another entry to vanish in the few microseconds between listing and reading it. */
	private static final int LISTING_ATTEMPTS = 50;

	/** {@code from.moveTo(to)}, retried while the source is still there and the target isn't (a held file). */
	public static void move(Filepath from, Filepath to, CopyOption... options) throws IOException
	{
		long deadline = System.currentTimeMillis() + retryMs;
		while (true)
		{
			try
			{
				java.util.function.BiPredicate<Filepath, Filepath> r = refuse;
				if (r != null && r.test(from, to))
				{
					throw new java.nio.file.AccessDeniedException(from.toString(), to.toString(), "refused by test");
				}
				from.moveTo(to, options);
				return;
			}
			catch (IOException e)
			{
				if (System.currentTimeMillis() >= deadline || !from.exists() || to.exists())
				{
					throw e;
				}
				log.debug("move {} -> {} refused ({}), retrying", from, to, e.toString());
				try
				{
					Thread.sleep(STEP_MS);
				}
				catch (InterruptedException ie)
				{
					Thread.currentThread().interrupt();
					throw e;
				}
			}
		}
	}

	/**
	 * Puts back or removes what an interrupted folder swap left in {@code accounts/}:
	 * <ul>
	 *   <li>{@code <hash>.repartitioned-<t>}: the account folder before its transactions were filed by month. When the
	 *   account folder is missing (the swap stopped between its two renames), or isn't the account ({@link #putBack}), it is
	 *   moved back. Otherwise the swap finished and only its deletion failed: removed.</li>
	 *   <li>{@code <hash>.building-<t>}: an unfinished build, removed when no client is building that account.</li>
	 * </ul>
	 * and moves aside an account whose closed months are in the format of a 2.0 build before the release ({@link
	 * #setAsideOldFormat}).
	 * Each entry is handled on its own; a failure is logged and the entry left for the next start.
	 *
	 * @param only one account hash, or null for every account
	 * @return entries handled
	 */
	public static int recoverLeftovers(Filepath accountsDir, String only)
	{
		int handled = 0;
		if (!accountsDir.exists())
		{
			return 0;
		}
		setAsideOldFormat(accountsDir, only);
		java.util.List<Filepath> found = new java.util.ArrayList<>();
		try (Stream<Filepath> files = Dirs.listing(accountsDir))
		{
			Iterator<Filepath> it = files.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				if (!f.equals(accountsDir) && f.isDirectory() && LEFTOVER.matcher(f.getFileName()).matches())
				{
					found.add(f);
				}
			}
		}
		catch (IOException e)
		{
			log.warn("couldn't list {} for leftovers", accountsDir, e);
			return 0;
		}
		found.sort(null);
		for (Filepath f : found)
		{
			Matcher m = LEFTOVER.matcher(f.getFileName());
			if (!m.matches() || (only != null && !only.equals(m.group(1))))
			{
				continue;
			}
			String hash = m.group(1);
			try
			{
				if ("repartitioned".equals(m.group(2)))
				{
					Filepath account = accountsDir.joinSegment(hash);
					if (putBack(f, account))
					{
						log.info("account {}: put back the folder an interrupted repartition left aside ({})", hash, f.getFileName());
					}
					else
					{
						Replaced.carry(f, account);
						f.deleteRecursively();
						log.info("account {}: removed {} (left by a finished repartition)", hash, f.getFileName());
					}
					handled++;
				}
				else if (removeUnfinishedBuild(accountsDir, hash, f))
				{
					handled++;
				}
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("couldn't recover {}; it stays for the next start", f, e);
			}
		}
		carryOverReplaced(accountsDir, only);
		return handled;
	}

	private static final Pattern REPLACED = Pattern.compile("([A-Za-z0-9_-]{1,64})\\.replaced-[0-9-]+");

	/** The crash came between a swap and carrying over what had been recorded in the account's place ({@link Replaced}). */
	private static void carryOverReplaced(Filepath accountsDir, String only)
	{
		java.util.Set<String> hashes = new java.util.TreeSet<>();
		try (Stream<Filepath> files = Dirs.listing(accountsDir))
		{
			files.forEach(f ->
			{
				Matcher m = REPLACED.matcher(f.getFileName());
				if (m.matches() && (only == null || only.equals(m.group(1))))
				{
					hashes.add(m.group(1));
				}
			});
		}
		catch (IOException e)
		{
			log.warn("couldn't list {} for folders set aside", accountsDir, e);
		}
		for (String hash : hashes)
		{
			Filepath account = accountsDir.joinSegment(hash);
			if (account.exists())
			{
				Replaced.carryOver(account);
			}
		}
	}

	/**
	 * Moves an account's folder back from where a swap put it, unless the account is there. A folder without any month, next to one
	 * that has some, isn't the account: somebody saved a file of it (its session) while it was away. It goes to {@code
	 * <name>.replaced-<t>}, as in a swap ({@link JournalBuilder}), and what was recorded in it is carried over ({@link Replaced}).
	 *
	 * @return false when the account is there
	 */
	public static boolean putBack(Filepath aside, Filepath account) throws IOException
	{
		if (isThere(account, aside))
		{
			return false;
		}
		if (account.exists())
		{
			move(account, Replaced.asideFor(account, System.currentTimeMillis()));
		}
		move(aside, account);
		Replaced.carryOver(account);
		return true;
	}

	/**
	 * {@code account} is the account, and {@code aside} what a swap left of it. When neither has a month, the state tells: an upgrade
	 * that failed before has one, and a folder that only came to be in between doesn't.
	 */
	public static boolean isThere(Filepath account, Filepath aside) throws IOException
	{
		return account.exists() && (hasMonth(account) || !hasMonth(aside) && (hasState(account) || !hasState(aside)));
	}

	/** The folder holds an account's state: it was made as an account, not by a client that saved some file of it. */
	public static boolean hasState(Filepath account)
	{
		return account.joinSegment(AccountStore.STATE_FILE).exists();
	}

	/** The folder holds at least one month of a journal. */
	public static boolean hasMonth(Filepath account) throws IOException
	{
		try (Stream<Filepath> files = Dirs.listing(account))
		{
			return files.anyMatch(f -> Months.parseFileName(f.getFileName()) != null);
		}
	}

	/** An account's folder, or what a rebuild or repartition moved aside and a start may put back in its place. */
	private static final Pattern ACCOUNT_FOLDER = Pattern.compile("([A-Za-z0-9_-]{1,64})(\\.(rebuild|repartitioned)-[0-9-]+)?");

	/**
	 * Account folders with closed months as {@code .jsonl.gz} (2.0 builds before the release) are moved to {@code
	 * <name>.old-format-<t>}, whole and for good: no build reads them, and showing the account without those months would
	 * look like lost history. The account then starts again from its 1.x file, like any upgrade.
	 */
	private static void setAsideOldFormat(Filepath accountsDir, String only)
	{
		try (Stream<Filepath> files = Dirs.listing(accountsDir))
		{
			Iterator<Filepath> it = files.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				Matcher m = ACCOUNT_FOLDER.matcher(f.getFileName());
				if (f.equals(accountsDir) || !f.isDirectory() || !m.matches() || (only != null && !only.equals(m.group(1)))
					|| !hasOldMonth(f))
				{
					continue;
				}
				String hash = m.group(1);
				Filepath aside = accountsDir.joinSegment(f.getFileName() + ".old-format-" + System.currentTimeMillis());
				try
				{
					move(f, aside);
					log.warn("account {}: its history was written by a 2.0 test build in a format that is no longer read. It was moved to"
						+ " {}, and the account is upgraded again from its 1.x file", hash, aside.getFileName());
				}
				catch (IOException e)
				{
					// stays read-only (MonthListing) until a start can move it
					log.warn("account {}: couldn't move its history in the old format aside", hash, e);
				}
			}
		}
		catch (IOException e)
		{
			log.warn("couldn't list {} for histories in the old format", accountsDir, e);
		}
	}

	private static boolean hasOldMonth(Filepath account) throws IOException
	{
		try (Stream<Filepath> files = Dirs.listing(account))
		{
			return files.anyMatch(f -> Months.isOldSealed(f.getFileName()));
		}
	}

	private static boolean removeUnfinishedBuild(Filepath accountsDir, String hash, Filepath staging) throws IOException
	{
		AccountLock lock = AccountLock.acquire(accountsDir, hash + ".build.lock");
		Object owner = new Object();
		try
		{
			if (!lock.tryLease(owner))
			{
				return false; // a client is building this account right now
			}
			try
			{
				staging.deleteRecursively();
				log.info("account {}: removed the unfinished build {}", hash, staging.getFileName());
				return true;
			}
			finally
			{
				lock.releaseLease(owner);
			}
		}
		finally
		{
			lock.close();
		}
	}
}
