package com.flippingutilities.v2.storage;

import java.io.IOException;
import java.util.Arrays;
import java.util.zip.CRC32;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * {@code account.json} and {@code account.json.bak}: the account state in memory, its stamp (to notice another
 * writer), the backup rotation and the copies kept of unreadable versions.
 *
 * <p>Ownership: one per {@link AccountStore}, used only from the store's caller thread (the ledger thread). Lease
 * checks are the caller's: {@link #save} writes unconditionally.
 */
@Slf4j
final class StateFile
{
	private final StoreContext ctx;
	private AccountState state;
	/** Size and mtime of account.json when it was last read or written ({@link StoreContext#stamp}). */
	private long[] stamp = new long[2];

	StateFile(StoreContext ctx)
	{
		this.ctx = ctx;
	}

	AccountState state()
	{
		return state;
	}

	/** True when account.json changed on disk since this store last read or wrote it (another client wrote it). */
	boolean changedOnDisk()
	{
		return !Arrays.equals(stamp, ctx.stamp(AccountStore.STATE_FILE));
	}

	/**
	 * Reads account.json, falling back to the backup, then to a fresh state.
	 *
	 * @param mergeHealth add the persisted health counters to this session's (false on a re-read: they already are)
	 */
	void load(boolean mergeHealth)
	{
		stamp = ctx.stamp(AccountStore.STATE_FILE);
		state = null;
		Filepath f = ctx.dir.joinSegment(AccountStore.STATE_FILE);
		if (!f.exists() && !ctx.dir.joinSegment(AccountStore.STATE_BACKUP).exists())
		{
			state = AccountState.fresh(ctx.accountHash, ctx.options.now(), ctx.options.getSchema());
			return;
		}
		for (String name : new String[]{AccountStore.STATE_FILE, AccountStore.STATE_BACKUP})
		{
			Filepath p = ctx.dir.joinSegment(name);
			if (!p.exists())
			{
				continue;
			}
			try
			{
				state = AccountState.parse(AtomicFiles.read(p));
				if (name.equals(AccountStore.STATE_BACKUP))
				{
					ctx.health.count(StorageHealth.Event.STATE_UNREADABLE);
				}
				break;
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("couldn't read {} of account {}", name, ctx.accountHash, e);
				keepUnreadable(p);
			}
		}
		if (state == null)
		{
			ctx.health.count(StorageHealth.Event.STATE_UNREADABLE);
			state = AccountState.fresh(ctx.accountHash, ctx.options.now(), ctx.options.getSchema());
		}
		if (!ctx.options.canWrite(state.version()))
		{
			ctx.markNewer();
		}
		if (mergeHealth)
		{
			ctx.health.merge(state.json().has("health") && state.json().get("health").isJsonObject()
				? state.json().getAsJsonObject("health") : null);
		}
	}

	/** Writes {@code account.json} (the caller checked the lease). Also persists the cumulative health counters. */
	void save() throws IOException
	{
		state.json().add("health", ctx.health.toJson());
		// this build writes its own schema's records into the account from now on: an older build must open it
		// read-only rather than drop keys it doesn't know (records.md §13, review recheck m2)
		state.json().addProperty("v", ctx.options.getSchema());
		byte[] data = state.toBytes();
		rotateBackup(data);
		AtomicFiles.write(ctx.dir, AccountStore.STATE_FILE, data);
		stamp = ctx.stamp(AccountStore.STATE_FILE);
	}

	/**
	 * Keeps the version being replaced as {@code account.json.bak}, so the fallback really is the previous state (a
	 * copy of the new bytes, as before, failed the same way the new file would). Copied, not moved: account.json is
	 * whole at every moment. Only a current file that parses is kept, and an unchanged save keeps the older backup.
	 */
	private void rotateBackup(byte[] next) throws IOException
	{
		Filepath current = ctx.dir.joinSegment(AccountStore.STATE_FILE);
		byte[] prev = current.exists() ? AtomicFiles.read(current) : null;
		if (prev == null)
		{
			if (!ctx.dir.joinSegment(AccountStore.STATE_BACKUP).exists())
			{
				// the first save: a backup from the start, as every build had one
				AtomicFiles.write(ctx.dir, AccountStore.STATE_BACKUP, next);
			}
			return;
		}
		if (Arrays.equals(prev, next))
		{
			return;
		}
		try
		{
			AccountState.parse(prev);
		}
		catch (RuntimeException e)
		{
			return; // an unreadable current file never replaces a good backup (load kept a copy of it)
		}
		AtomicFiles.write(ctx.dir, AccountStore.STATE_BACKUP, prev);
	}

	/**
	 * Copies an unreadable state file aside before anything can overwrite it ({@code <name>.unreadable-<crc>}: one copy
	 * per distinct content, however often the store is opened).
	 */
	private void keepUnreadable(Filepath p)
	{
		try
		{
			byte[] data = AtomicFiles.read(p);
			CRC32 c = new CRC32();
			c.update(data);
			Filepath copy = ctx.dir.joinSegment(p.getFileName() + ".unreadable-" + Long.toHexString(c.getValue()));
			if (!copy.exists())
			{
				AtomicFiles.write(ctx.dir, copy.getFileName(), data);
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("couldn't keep a copy of unreadable {} of account {}", p.getFileName(), ctx.accountHash, e);
		}
	}
}
