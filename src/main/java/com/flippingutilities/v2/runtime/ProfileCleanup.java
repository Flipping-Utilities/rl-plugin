package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.Asides;
import com.flippingutilities.v2.storage.Dirs;
import com.flippingutilities.v2.storage.Inbox;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.Replaced;
import com.flippingutilities.v2.storage.export.BackupService;
import com.flippingutilities.v2.storage.export.RollingBackups;
import com.flippingutilities.v2.storage.v1.V1Archive;
import com.flippingutilities.v2.storage.v1.V1BackupFile;
import com.flippingutilities.v2.storage.v1.V1Files;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Removes the copies of an account's history that nothing needs any more (docs/v2/storage.md, "Copies 2.0 removes"):
 * 1.x's own {@code <name>.backup.json}, the folders a rebuild, a restore or a failed upgrade set aside, and older
 * automatic backups. The v1 file itself is replaced by a compressed copy once nothing needs it ({@link V1Archive}).
 * <p>
 * A copy goes only after another one was read back in full, or after {@link #ASIDE_MS} when newer copies took its
 * place. A step that fails is logged and tried again at the next run; a crash between two steps leaves both copies, or a
 * folder already renamed to {@code .deleting-} that the next run finishes.
 * <p>
 * Runs on the migration thread (it reads whole histories), so never next to an upgrade or a rebuild of this client.
 * What touches an account's folders goes through {@link Owner}, on the ledger thread.
 */
@Slf4j
final class ProfileCleanup
{
	/** How long a folder set aside by a restore or a failed upgrade stays. */
	static final long ASIDE_MS = 30L * 24 * 3600_000L;

	/** Folders set aside: {@code <hash>.<why>-<ms>[-n]}. */
	private static final Pattern ASIDE = Pattern.compile(
		"([A-Za-z0-9_-]{1,64})\\.(rebuild|before-restore|before-unclaim|failed|stale|replaced)-(\\d+)(?:-(\\d+))?");
	private static final String DELETING = ".deleting-";

	/** The runtime's side: which accounts are open, and folder moves that can't race a rebuild. */
	interface Owner
	{
		/** True while this client writes the profile and isn't stopping. */
		boolean writing();

		/** The open, completely upgraded accounts. */
		List<Account> accounts() throws Exception;

		/** Runs {@code move} on the ledger thread if the account is still open and no rebuild has started; else false. */
		boolean move(String hash, Move move) throws Exception;

		/** The same for the account's v1 file, if nothing needs it as it is ({@link Account#isV1Unused}) still. */
		boolean replaceV1(String hash, String v1File, Move move) throws Exception;

		/** Imports a file 1.x saved for the account (inside a {@link Move}). */
		V1Archive.Importer importer(String hash);

		/** The account's v1 file was put back by hand: nothing takes it for one 2.0 took away any more. */
		void v1PutBack(String hash) throws Exception;

		/** 1.x's backup of this account was removed now. */
		void v1BackupRemoved(String hash) throws Exception;
	}

	interface Move
	{
		void run() throws IOException;
	}

	/** What the cleanup needs to know of an account. */
	@Value
	static class Account
	{
		String hash;
		/** Its v1 file, or null. */
		String v1File;
		/** SHA-256 of the v1 file as 2.0 last read it in full; null when it never did (a failed upgrade). */
		String v1Sha;
		/** When 2.0 last removed 1.x's backup of it, 0 if never. */
		long v1BackupRemovedAt;
		/** 2.0 took its v1 file away before, and the compressed copy stood in. */
		boolean v1Compressed;
		/** Confirmed long enough ago, and nothing of the v1 file waits: it can be kept compressed. */
		boolean v1Unused;
	}

	private final ProfileStore profile;
	private final Owner owner;
	/** Tests: told each step before the next one happens (throws to stop there, like a crash). */
	volatile java.util.function.Consumer<String> stepHook;

	ProfileCleanup(ProfileStore profile, Owner owner)
	{
		this.profile = profile;
		this.owner = owner;
	}

	/** One pass over the whole profile. */
	void run()
	{
		if (!owner.writing())
		{
			return;
		}
		List<Account> accounts;
		try
		{
			accounts = owner.accounts();
		}
		catch (Exception e)
		{
			log.debug("no cleanup now", e);
			return;
		}
		for (Account a : accounts)
		{
			step("1.x backup of " + a.hash, () -> v1Backup(a));
			step("1.x file of " + a.hash, () -> v1File(a));
		}
		step("temporary files of 1.x copies", () -> V1Archive.removeStaleTmp(profile));
		step("temporary files of 1.x writes", () -> V1Files.removeStaleTmp(profile.gameRoot()));
		step("folders set aside", () -> foldersSetAside(accounts));
		step("older automatic backups", () -> RollingBackups.prune(profile, owner::writing));
	}

	private interface Step
	{
		void run() throws Exception;
	}

	private void step(String what, Step s)
	{
		if (!owner.writing())
		{
			return;
		}
		try
		{
			s.run();
		}
		catch (Exception e)
		{
			log.warn("cleanup: {} stays for now", what, e);
		}
	}

	private void hook(String step)
	{
		java.util.function.Consumer<String> h = stepHook;
		if (h != null)
		{
			h.accept(step);
		}
	}

	private void v1Backup(Account a) throws Exception
	{
		if (a.v1File != null && a.v1Sha != null && !a.v1Sha.isEmpty()
			&& V1BackupFile.remove(profile, a.hash, a.v1File, a.v1Sha, a.v1BackupRemovedAt, owner::writing))
		{
			owner.v1BackupRemoved(a.hash);
		}
	}

	/** The v1 file of an account that no longer needs it is replaced by a compressed copy. */
	private void v1File(Account a) throws Exception
	{
		if (a.v1File != null && V1Archive.leftAside(profile.gameRoot(), a.hash))
		{
			owner.move(a.hash, () -> V1Archive.settle(profile.gameRoot(), a.hash, a.v1File, profile.options(), owner.importer(a.hash)));
			return; // what 1.x saved is imported first
		}
		if (a.v1File != null && a.v1Compressed && V1Archive.putBackByHand(profile, a.hash, a.v1File))
		{
			log.info("account {}: {} is there again: it stays for a while, like one 2.0 puts back", a.hash, a.v1File);
			owner.v1PutBack(a.hash);
			return;
		}
		if (!a.v1Unused || a.v1File == null || a.v1Sha == null)
		{
			return;
		}
		V1Archive.Ready ready = V1Archive.prepare(profile, a.hash, a.v1File, a.v1Sha);
		if (ready == null)
		{
			return;
		}
		hook("compressed " + a.v1File);
		boolean[] replaced = {false};
		owner.replaceV1(a.hash, a.v1File, () -> replaced[0] = V1Archive.replace(profile.gameRoot(), ready,
			profile.options(), owner.importer(a.hash), this::hook));
		if (replaced[0])
		{
			log.info("account {}: {} is kept compressed now ({} bytes before)", a.hash, a.v1File, ready.getSize());
		}
	}

	// ------------------------------------------------------------------ folders set aside

	private void foldersSetAside(List<Account> accounts) throws IOException
	{
		List<Filepath> found = new ArrayList<>();
		try (Stream<Filepath> files = Dirs.listing(profile.accountsDir()))
		{
			Iterator<Filepath> it = files.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				if (f.isDirectory())
				{
					found.add(f);
				}
			}
		}
		for (Filepath f : found)
		{
			if (f.getFileName().contains(DELETING))
			{
				step(f.getFileName(), () -> delete(f)); // a deletion that was interrupted
				continue;
			}
			Matcher m = ASIDE.matcher(f.getFileName());
			// an account that isn't open (nothing could take the folder's place): its folders stay
			if (m.matches() && accounts.stream().anyMatch(a -> a.hash.equals(m.group(1))))
			{
				step(f.getFileName(), () -> setAside(f, m.group(1), m.group(2), Long.parseLong(m.group(3))));
			}
		}
	}

	private void setAside(Filepath folder, String hash, String why, long at) throws Exception
	{
		boolean old = profile.options().now() - at >= ASIDE_MS;
		boolean rebuild = "rebuild".equals(why);
		if (!old && !rebuild)
		{
			return;
		}
		boolean history = rebuild || Asides.RESTORE.equals(why) || Asides.UNCLAIM.equals(why);
		if (!redundant(folder, hash, history, old, at))
		{
			return;
		}
		hook("checked " + folder.getFileName());
		// renamed first: a half-deleted folder must never be taken for a history to put back
		Filepath gone = profile.accountsDir().joinSegment(hash + DELETING + folder.getFileName().substring(hash.length() + 1));
		if (!owner.move(hash, () -> folder.moveTo(gone)))
		{
			return;
		}
		hook("renamed " + folder.getFileName());
		if (!delete(gone))
		{
			return;
		}
		log.info("account {}: removed {}, set aside by {}", hash, folder.getFileName(),
			rebuild ? "a rebuild" : history ? "a restore" : "an upgrade that didn't finish");
	}

	/** File by file, and no further once the client closes: the next run goes on. False when something of it is left. */
	private boolean delete(Filepath folder) throws IOException
	{
		List<Filepath> all;
		try (Stream<Filepath> files = folder.walk(Integer.MAX_VALUE))
		{
			all = files.sorted(java.util.Comparator.reverseOrder()).collect(java.util.stream.Collectors.toList());
		}
		for (Filepath f : all)
		{
			if (!owner.writing())
			{
				return false;
			}
			hook("deletes " + folder.getFileName());
			f.deleteIfExists();
		}
		return true;
	}

	/**
	 * True when deleting the folder loses nothing the user could want back.
	 *
	 * @param history the account's history as a rebuild or a restore replaced it (else a conversion that didn't finish,
	 *                made from the v1 file, which stays)
	 * @param old     {@link #ASIDE_MS} passed
	 */
	private boolean redundant(Filepath folder, String hash, boolean history, boolean old, long at) throws IOException
	{
		try (AccountStore s = AccountStore.open(profile.accountsDir(), folder.getFileName(), profile.options()))
		{
			if (!new Inbox(s).pending().isEmpty() && !Replaced.isRecorded(folder))
			{
				log.info("account {}: {} stays: it holds offers that were never journaled", hash, folder.getFileName());
				return false;
			}
			if (!history)
			{
				return true;
			}
			if (!old && keptAsEvidence(folder))
			{
				return false;
			}
			int newer = 0;
			for (Filepath b : RollingBackups.list(profile, hash))
			{
				if (!b.getFileName().endsWith(".jsonl.gz"))
				{
					continue;
				}
				newer += RollingBackups.stamp(b.getFileName()) > at ? 1 : 0;
				if (holds(b, s, hash))
				{
					return true;
				}
			}
			// its own backup was rotated out by newer ones: the folder follows it
			return old && newer >= RollingBackups.KEEP;
		}
	}

	private static boolean holds(Filepath backup, AccountStore folder, String hash)
	{
		try
		{
			return BackupService.holds(() -> RollingBackups.open(backup), folder, hash);
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("the backup {} can't be read ({})", backup.getFileName(), e.toString());
			return false;
		}
	}

	/** Bytes 2.0 couldn't read and copied aside: only in this folder, no backup has them. */
	private static boolean keptAsEvidence(Filepath folder) throws IOException
	{
		try (Stream<Filepath> files = Dirs.listing(folder))
		{
			return files.map(Filepath::getFileName).anyMatch(n -> n.contains(AccountStore.TORN_SUFFIX)
				|| n.contains(".damaged-") || n.contains(".unreadable-") || n.endsWith(".newer"));
		}
	}
}
