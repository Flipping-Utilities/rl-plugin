package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.RecordFormatException;
import com.flippingutilities.v2.model.RecordValidator;
import com.flippingutilities.v2.model.UnknownRecord;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Every account store of one game root ({@code plugin-data/<plugin>/} or its {@code hardcore/} folder), under
 * {@code accounts/}, plus the profile journal {@code accounts/profile.jsonl} for records spanning accounts (groups).
 *
 * <p>Nothing of v2 is written at the game root itself: 1.x lists every {@code *.json} file there as an account, so a
 * rollback to 1.x must not find new ones (docs/v2/storage.md, "Rollback").</p>
 */
@Slf4j
public final class ProfileStore implements AutoCloseable
{
	public static final String ACCOUNTS_DIR = "accounts";
	public static final String PROFILE_JOURNAL = "profile.jsonl";
	public static final String PROFILE_LOCK = "profile.lock";

	private final Filepath gameRoot;
	private final Filepath accountsDir;
	private final StoreOptions options;
	private final Map<String, AccountStore> open = new LinkedHashMap<>();
	private final StorageHealth profileHealth = new StorageHealth();
	private AccountLock profileLock;
	private volatile UnaryOperator<String> characterIds = name -> null;

	public ProfileStore(Filepath gameRoot, StoreOptions options) throws IOException
	{
		this(gameRoot, gameRoot.joinSegment(ACCOUNTS_DIR), options);
	}

	/**
	 * A store whose journals live elsewhere than {@code <gameRoot>/accounts} while v1 files are still read from the
	 * game root (W3: the migration preview converts into a throwaway folder).
	 */
	public ProfileStore(Filepath gameRoot, Filepath accountsDir, StoreOptions options) throws IOException
	{
		this.gameRoot = gameRoot;
		this.accountsDir = accountsDir;
		this.options = options;
		accountsDir.createDirectories();
	}

	public Filepath gameRoot()
	{
		return gameRoot;
	}

	public Filepath accountsDir()
	{
		return accountsDir;
	}

	public StoreOptions options()
	{
		return options;
	}

	/** @param ids the account hash of the one character RuneLite knows by a name, null when it knows none or several */
	public void setCharacterIds(UnaryOperator<String> ids)
	{
		characterIds = ids;
	}

	/** Whose a 1.x file that doesn't say so is, by its name; null when nobody can tell. Any thread. */
	public String characterId(String displayName)
	{
		return characterIds.apply(displayName);
	}

	/** Account hashes with a folder holding account.json or a journal, sorted. */
	public List<String> accounts() throws IOException
	{
		TreeSet<String> out = new TreeSet<>();
		try (Stream<Filepath> files = Dirs.listing(accountsDir))
		{
			Iterator<Filepath> it = files.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				String name = f.getFileName();
				if (!f.isDirectory() || f.equals(accountsDir) || !name.matches("[A-Za-z0-9_.-]{1,64}")
					|| name.indexOf('.') >= 0)
				{
					continue;
				}
				if (f.joinSegment(AccountStore.STATE_FILE).exists() || hasJournal(f))
				{
					out.add(name);
				}
			}
		}
		return new ArrayList<>(out);
	}

	private static boolean hasJournal(Filepath dir) throws IOException
	{
		try (Stream<Filepath> files = Dirs.listing(dir))
		{
			return files.anyMatch(f -> Months.parseFileName(f.getFileName()) != null);
		}
	}

	/** The (cached) store of an account, opened on first use. */
	public synchronized AccountStore account(String accountHash) throws IOException
	{
		AccountStore s = open.get(accountHash);
		if (s == null)
		{
			s = AccountStore.open(accountsDir, accountHash, options);
			open.put(accountHash, s);
		}
		return s;
	}

	/** Whether the account has a folder here ({@link #account} makes one). */
	public synchronized boolean has(String accountHash)
	{
		return open.containsKey(accountHash) || accountsDir.joinSegment(accountHash).exists();
	}

	/** Closes and forgets a cached store (before replacing its folder: restore, attach). */
	public synchronized void closeAccount(String accountHash)
	{
		AccountStore s = open.remove(accountHash);
		if (s != null)
		{
			s.close();
		}
	}

	public StorageHealth profileHealth()
	{
		return profileHealth;
	}

	// ------------------------------------------------------------------ profile journal

	private synchronized AccountLock profileLock() throws IOException
	{
		if (profileLock == null)
		{
			profileLock = AccountLock.acquire(accountsDir, PROFILE_LOCK);
		}
		return profileLock;
	}

	/**
	 * Appends profile records (groups) as one write. Positions are byte offsets in {@code profile.jsonl}.
	 *
	 * @return the positions of the records
	 */
	public long[] appendProfile(List<? extends LedgerRecord> records, long[] arrivals) throws IOException
	{
		Filepath f = accountsDir.joinSegment(PROFILE_JOURNAL);
		long[] positions = new long[records.size()];
		try (AccountLock.Held ignored = profileLock().exclusive())
		{
			repairTail(f);
			long size = f.exists() ? f.size() : 0;
			StringBuilder sb = new StringBuilder();
			if (size == 0)
			{
				sb.append(JournalLines.encode(HeaderRecord.builder().version(options.getSchema()).createdAt(options.now())
					.app(options.getApp()).build(), options.now(), null)).append('\n');
			}
			long pos = size + sb.toString().getBytes(StandardCharsets.UTF_8).length;
			for (int i = 0; i < records.size(); i++)
			{
				LedgerRecord r = records.get(i);
				if (!(r instanceof UnknownRecord) && !RecordValidator.isValid(r))
				{
					throw new IllegalArgumentException("invalid " + r.kind() + " record: " + RecordValidator.problems(r));
				}
				String line = JournalLines.encode(r, arrivals[i], null);
				positions[i] = pos;
				sb.append(line).append('\n');
				pos += line.getBytes(StandardCharsets.UTF_8).length + 1;
			}
			JournalFile.append(f, sb.toString().getBytes(StandardCharsets.UTF_8), options.isFsync());
		}
		return positions;
	}

	/**
	 * A torn last line (a crash mid-append) is repaired like an account journal's ({@link JournalFile}) before the next
	 * append: a whole record gets its newline, anything else is saved to {@code profile.jsonl.torn-<ms>} and cut.
	 * Appending a newline after any fragment, as before, left a malformed line in the journal for good.
	 */
	private void repairTail(Filepath f) throws IOException
	{
		JournalFile.Tail t = JournalFile.repairTail(f, options.now());
		if (t != JournalFile.Tail.CLEAN)
		{
			profileHealth.count(StorageHealth.Event.TORN_TAIL_REPAIRED);
			log.warn("{} had a torn last line ({})", f.getFileName(),
				t == JournalFile.Tail.COMPLETED ? "a whole record: its newline was added" : "saved aside and cut");
		}
	}

	/** Receives profile records with their position (byte offset) and arrival. */
	public interface ProfileSink
	{
		void accept(long position, long arrivedAt, LedgerRecord record);
	}

	public void loadProfile(ProfileSink sink) throws IOException
	{
		Filepath f = accountsDir.joinSegment(PROFILE_JOURNAL);
		if (!f.exists())
		{
			return;
		}
		List<Object[]> buffer = new ArrayList<>();
		try (AccountLock.Held ignored = profileLock().shared();
			FileChannel ch = f.openFileChannel(StandardOpenOption.READ))
		{
			LineScanner.scan(Channels.newInputStream(ch), 0, (off, len, text) ->
			{
				try
				{
					JournalLines.Decoded d = JournalLines.decode(text, 0);
					if (!(d.record instanceof HeaderRecord))
					{
						buffer.add(new Object[]{off, d.arrivedAt, d.record});
					}
				}
				catch (RecordFormatException | IllegalArgumentException e)
				{
					profileHealth.count(StorageHealth.Event.MALFORMED_LINE);
				}
			});
		}
		for (Object[] o : buffer)
		{
			sink.accept((Long) o[0], (Long) o[1], (LedgerRecord) o[2]);
		}
	}

	/** Receives raw lines. */
	public interface LineSink
	{
		void accept(String line) throws IOException;
	}

	/** Every whole line of {@code profile.jsonl}, verbatim (backups). */
	public void readProfileLines(LineSink sink) throws IOException
	{
		Filepath f = accountsDir.joinSegment(PROFILE_JOURNAL);
		if (!f.exists())
		{
			return;
		}
		try (AccountLock.Held ignored = profileLock().shared();
			FileChannel ch = f.openFileChannel(StandardOpenOption.READ))
		{
			LineScanner.scan(Channels.newInputStream(ch), 0, (off, len, text) -> sink.accept(text));
		}
	}

	/**
	 * Appends the lines {@code profile.jsonl} doesn't already hold, verbatim and in order (restore). Group records
	 * are upserts by id, so merging two histories keeps both.
	 *
	 * @return the number of lines appended
	 */
	public int mergeProfileLines(List<String> lines) throws IOException
	{
		if (lines.isEmpty())
		{
			return 0;
		}
		Filepath f = accountsDir.joinSegment(PROFILE_JOURNAL);
		try (AccountLock.Held ignored = profileLock().exclusive())
		{
			java.util.Set<String> present = new java.util.HashSet<>();
			repairTail(f);
			long size = f.exists() ? f.size() : 0;
			if (size > 0)
			{
				try (FileChannel ch = f.openFileChannel(StandardOpenOption.READ))
				{
					LineScanner.scan(Channels.newInputStream(ch), 0, (off, len, text) -> present.add(text));
				}
			}
			StringBuilder sb = new StringBuilder();
			int n = 0;
			for (String l : lines)
			{
				boolean header = l.startsWith("{\"k\":\"" + com.flippingutilities.v2.model.Kinds.HEADER + "\"");
				if ((header && size > 0) || !present.add(l))
				{
					continue;
				}
				sb.append(l).append('\n');
				n++;
			}
			if (n > 0)
			{
				JournalFile.append(f, sb.toString().getBytes(StandardCharsets.UTF_8), options.isFsync());
			}
			return n;
		}
	}

	@Override
	public synchronized void close()
	{
		for (AccountStore s : open.values())
		{
			s.close();
		}
		open.clear();
		if (profileLock != null)
		{
			profileLock.close();
			profileLock = null;
		}
	}
}
