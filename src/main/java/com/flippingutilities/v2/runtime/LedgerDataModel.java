package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.data.AnonymisedHistoryExport;
import com.flippingutilities.v2.data.DataModel;
import com.flippingutilities.v2.data.HistoryCsv;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.utilities.TimeRange;
import com.flippingutilities.v2.settings.BuildInfo;
import com.flippingutilities.v2.storage.export.CsvExporter;
import com.flippingutilities.v2.storage.v1.V1Archive;
import com.flippingutilities.v2.ui.model.AccountRef;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.runelite.client.util.Filepath;

/**
 * The Data screen over 2.0: accounts from the runtime ({@link AccountDirectory}), the upgrade state and its optional
 * review, the frozen 1.x file and the escape hatch ("write my 2.0 trades into it"), CSV from the journals
 * ({@link V2Runtime#exportCsv}), backup and restore, and delete ({@link V2Runtime#deleteAccount}). Account groups and
 * standing rules have no 2.0 screen yet ("not yet").
 * <p>
 * Off the EDT except {@link #accounts} and the status getters, which only read the runtime's status map.
 */
public final class LedgerDataModel implements DataModel
{
	static final String NOT_RECORDED = "Only for an account 2.0 records";

	private final Supplier<V2Runtime> runtimes;
	private final AccountDirectory directory;
	private final HistoryCsv csv = new Csv();
	private final Function<String, CompletableFuture<Boolean>> review;
	private final Consumer<String> openSetup;

	/**
	 * @param review "Review…" for an account hash ({@link V2Runtime#review}: its numbers are computed in the background)
	 * @param openSetup opens the setup window on an account hash (it shows progress until the numbers are ready)
	 */
	public LedgerDataModel(Supplier<V2Runtime> runtimes, AccountDirectory directory,
		Function<String, CompletableFuture<Boolean>> review, Consumer<String> openSetup)
	{
		this.runtimes = runtimes;
		this.directory = directory;
		this.review = review;
		this.openSetup = openSetup;
	}

	private MigrationStatus status(Account account)
	{
		V2Runtime r = runtimes.get();
		if (r == null)
		{
			return null;
		}
		MigrationStatus s = r.statusOf(account.key);
		return s != null ? s : r.statusOf(account.name);
	}

	@Override
	public List<Account> accounts()
	{
		List<Account> out = new ArrayList<>();
		for (AccountRef a : directory.accounts())
		{
			out.add(new Account(a.getId(), a.getDisplayName(), a.getFormerNames(), a.isLoggedIn()));
		}
		return out;
	}

	private V2Runtime running()
	{
		V2Runtime r = runtimes.get();
		if (r == null)
		{
			throw new IllegalStateException("2.0 isn't running");
		}
		return r;
	}

	@Override
	public Migration migration(Account account)
	{
		MigrationStatus s = status(account);
		if (s == null)
		{
			return new Migration(Migration.State.NOT_AVAILABLE, null, null, false);
		}
		String detail = s.isUpgraded() && s.getMode() != null && s.getV1File() != null
			? "All time " + UiFormat.gp(s.getV1AllTime()) + " → " + UiFormat.gp(s.getV2AllTime()) : null;
		String choice = s.getMode() == null ? null : s.getMode().label();
		boolean canReview = s.isUpgraded() && s.getV1File() != null && s.getAccountHash() != null;
		switch (s.getState())
		{
			case MIGRATED:
				return new Migration(Migration.State.WAITING_FOR_CONFIRMATION, choice, detail, canReview);
			case CONFIRMED:
				return new Migration(Migration.State.CONFIRMED, s.getV1File() == null ? "New in 2.0" : choice, detail,
					canReview);
			case WIZARD:
			case REVIEW:
				return new Migration(Migration.State.NEEDS_SETUP, choice, detail, canReview);
			case FAILED:
				return new Migration(Migration.State.FAILED, null, s.getError(), canReview);
			default:
				return new Migration(Migration.State.IN_PROGRESS, null, null, false);
		}
	}

	@Override
	public void reviewUpgrade(Account account)
	{
		MigrationStatus s = status(account);
		if (s == null || !s.isUpgraded() || s.getAccountHash() == null || s.getV1File() == null)
		{
			throw new IllegalStateException("This account wasn't upgraded from a 1.x file");
		}
		if (!Boolean.TRUE.equals(review.apply(s.getAccountHash()).join()))
		{
			throw new IllegalStateException("Couldn't review it: its 1.x file is gone, or it is being rebuilt");
		}
		openSetup.accept(s.getAccountHash());
	}

	/** Blocks on the runtime for an upgraded account (its 1.x write times): call off the EDT. */
	@Override
	public V1File v1File(Account account)
	{
		MigrationStatus s = status(account);
		if (s == null || !s.isUpgraded() || s.getAccountHash() == null)
		{
			// not upgraded yet: its 1.x file is all there is
			return new V1File(V1File.State.ONLY_STORE, s == null || s.getV1File() == null ? account.name + ".json" : s.getV1File(),
				null, null);
		}
		long[] t = runtimes.get().v1Times(s.getAccountHash()).join();
		Instant written = t == null || t[0] == 0 ? null : Instant.ofEpochMilli(t[0]);
		Instant frozen = t == null || t[1] == 0 ? null : Instant.ofEpochMilli(t[1]);
		if (s.getV1File() == null)
		{
			return new V1File(V1File.State.NONE, account.name + ".json", written, null);
		}
		return new V1File(t != null && t[2] != 0 ? V1File.State.COMPRESSED : V1File.State.FROZEN, s.getV1File(), written, frozen,
			t != null && t[3] != 0, t != null && t[4] != 0);
	}

	@Override
	public String confirmUpgradeUnavailableReason(Account account)
	{
		MigrationStatus s = status(account);
		return s != null && s.getState() == MigrationStatus.State.MIGRATED && s.getAccountHash() != null ? null
			: "Only while the upgrade waits for your confirmation";
	}

	@Override
	public void confirmUpgrade(Account account)
	{
		MigrationStatus s = status(account);
		if (s == null || s.getAccountHash() == null || runtimes.get().confirm(s.getAccountHash()).join() == 0)
		{
			throw new IllegalStateException("Couldn't confirm: another client may be running this account");
		}
	}

	@Override
	public void restoreV1File(Account account)
	{
		MigrationStatus s = status(account);
		if (s == null || s.getAccountHash() == null)
		{
			throw new IllegalStateException(NOT_RECORDED);
		}
		running().putV1Back(s.getAccountHash()).join();
	}

	@Override
	public String writeV1CopyUnavailableReason(Account account)
	{
		MigrationStatus s = status(account);
		return s != null && s.isUpgraded() && s.getAccountHash() != null ? null : "Only for an account 2.0 records";
	}

	@Override
	public String writeV1Copy(Account account)
	{
		MigrationStatus s = status(account);
		if (s == null || s.getAccountHash() == null)
		{
			throw new IllegalStateException("This account isn't recorded by 2.0");
		}
		V2Runtime.V1CopyResult r = runtimes.get().writeV1Copy(s.getAccountHash()).join();
		if (r.getWritten() == 0)
		{
			throw new IllegalStateException(r.getSkipped().isEmpty() ? "Nothing was written" : r.getSkipped().get(0));
		}
		return "Your 2.0 trades are in " + account.name + ".json. A 1.x client opened now shows them";
	}

	@Override
	public List<Group> groups()
	{
		return Collections.emptyList();
	}

	@Override
	public GroupPreview previewGroupChange(Account account, String groupId)
	{
		return new GroupPreview(false, "Account groups don't have a screen in 2.0 yet; nothing was changed");
	}

	@Override
	public void applyGroupChange(Account account, String groupId)
	{
		throw new UnsupportedOperationException("Account groups don't have a screen in 2.0 yet");
	}

	@Override
	public List<Rule> rules(Account account)
	{
		return Collections.emptyList();
	}

	@Override
	public void turnOffRule(Account account, Rule rule)
	{
		throw new UnsupportedOperationException("Standing rules don't have a screen in 2.0 yet");
	}

	@Override
	public HistoryCsv csv()
	{
		return csv;
	}

	@Override
	public String backupUnavailableReason()
	{
		return runtimes.get() == null ? "2.0 isn't running" : null;
	}

	/** The account's hash when it is upgraded and open here (backups are 2.0 journals), else null. */
	private String upgradedHash(Account account)
	{
		MigrationStatus s = status(account);
		return s != null && s.isUpgraded() && s.getAccountHash() != null ? s.getAccountHash() : null;
	}

	@Override
	public String backupUnavailableReason(Account account)
	{
		return account != null && upgradedHash(account) != null ? null : NOT_RECORDED;
	}

	@Override
	public void backup(Account account, Filepath file) throws Exception
	{
		String hash = upgradedHash(account);
		if (hash == null)
		{
			throw new IllegalStateException(NOT_RECORDED);
		}
		runtimes.get().backupTo(hash, file).join();
	}

	@Override
	public String restorePreview(Account account, Filepath file) throws Exception
	{
		String hash = upgradedHash(account);
		if (hash == null)
		{
			throw new IllegalStateException(NOT_RECORDED);
		}
		com.flippingutilities.v2.storage.export.BackupService.Summary s = V2Runtime.inspectBackup(file);
		if (!s.accounts.contains(hash))
		{
			throw new IllegalStateException("This backup is of another account" + (s.accounts.isEmpty() ? "" : " ("
				+ s.accounts.size() + " in it)") + "; choose a backup of " + account.name);
		}
		int months = 0;
		long lines = 0;
		for (java.util.Map.Entry<String, Integer> m : s.months.entrySet())
		{
			if (m.getKey().startsWith(hash + "/"))
			{
				months++;
				lines += m.getValue();
			}
		}
		String when = s.backedUpAt > 0 ? java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy HH:mm", java.util.Locale.ENGLISH)
			.format(Instant.ofEpochMilli(s.backedUpAt).atZone(java.time.ZoneId.systemDefault())) : "an unknown date";
		return "This backup of " + account.name + " was made on " + when + ": " + lines + " records over " + months
			+ " month" + (months == 1 ? "" : "s") + ".\n\nRestoring replaces " + account.name + "'s current 2.0 history with it."
			+ "\nThe current history isn't deleted: a backup of it is saved first, and it is kept aside in the accounts"
			+ " folder for 30 days.\nTrades recorded since the backup aren't in it (the history kept aside still has them).";
	}

	@Override
	public RestoreReport restore(Account account, Filepath file) throws Exception
	{
		String hash = upgradedHash(account);
		if (hash == null)
		{
			throw new IllegalStateException(NOT_RECORDED);
		}
		com.flippingutilities.v2.storage.export.BackupService.Summary s = runtimes.get().restoreFrom(hash, file).join();
		return new RestoreReport(s.lines, 0, 0);
	}

	/** The 1.x file of an account (upgraded or not), or null when it has none. */
	private String v1FileName(Account account)
	{
		MigrationStatus s = status(account);
		return s == null ? null : s.getV1File();
	}

	@Override
	public void copyV1File(Account account, Filepath target) throws Exception
	{
		String name = v1FileName(account);
		Filepath source = name == null ? null : running().profile().gameRoot().joinSegment(name);
		if (source == null || !source.exists())
		{
			throw new java.io.IOException(account.name + " has no 1.x file here");
		}
		source.copyTo(target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		if (target.size() != source.size())
		{
			throw new java.io.IOException("the copy of " + name + " is incomplete");
		}
	}

	/** Every 1.x account file of the game folder, as 1.x wrote it (the corpus export reads them raw). */
	@Override
	public AnonymisedHistoryExport.Summary exportAnonymised(Filepath file) throws Exception
	{
		Filepath root = running().profile().gameRoot();
		List<AnonymisedHistoryExport.Source> sources = new ArrayList<>();
		for (com.flippingutilities.v2.storage.v1.V1Files.Candidate c : com.flippingutilities.v2.storage.v1.V1Files.scan(running().profile()))
		{
			Filepath f = root.joinSegment(c.getFile());
			sources.add(f::openBufferedReader);
		}
		// and those 2.0 keeps compressed
		running().v1FilesByAccount().forEach((hash, name) ->
		{
			if (V1Archive.standsIn(root, hash))
			{
				sources.add(() -> new java.io.BufferedReader(new java.io.InputStreamReader(V1Archive.source(root, hash, name).open(),
					java.nio.charset.StandardCharsets.UTF_8)));
			}
		});
		try (java.io.BufferedWriter out = file.openBufferedWriter())
		{
			return AnonymisedHistoryExport.write(sources, BuildInfo.get().version(), System.currentTimeMillis(), out);
		}
	}

	@Override
	public String deleteBlockedReason(Account account)
	{
		V2Runtime r = runtimes.get();
		if (r == null)
		{
			return "2.0 isn't running";
		}
		if (account.loggedIn)
		{
			return "You can't delete the account you're logged in on";
		}
		MigrationStatus s = status(account);
		if (s == null)
		{
			return "Nothing of this account is stored here";
		}
		if (s.getState() == MigrationStatus.State.RUNNING || s.getState() == MigrationStatus.State.QUEUED)
		{
			return "Its upgrade is running; try again once it is done";
		}
		return null;
	}

	@Override
	public String deletableV1File(Account account)
	{
		MigrationStatus s = status(account);
		// an account not upgraded yet only has its 1.x file: deleting it is deleting the account. One kept compressed goes
		// with the account
		return s != null && s.isUpgraded() && s.getV1File() != null
			&& running().profile().gameRoot().joinSegment(s.getV1File()).exists() ? s.getV1File() : null;
	}

	@Override
	public boolean compressedV1GoesAlong(Account account)
	{
		MigrationStatus s = status(account);
		return s != null && s.getAccountHash() != null && V1Archive.standsIn(running().profile().gameRoot(), s.getAccountHash());
	}

	@Override
	public void delete(Account account) throws Exception
	{
		delete(account, false);
	}

	@Override
	public void delete(Account account, boolean alsoV1File) throws Exception
	{
		String why = deleteBlockedReason(account);
		if (why != null)
		{
			throw new IllegalStateException(why);
		}
		MigrationStatus s = status(account);
		String id = s.isUpgraded() && s.getAccountHash() != null ? s.getAccountHash() : s.getV1File();
		running().deleteAccount(id, alsoV1File).join();
	}

	@Override
	public String buildLabel()
	{
		return BuildInfo.get().toString();
	}

	/** CSV over the journals of the accounts 2.0 records (one header; rows of every account asked for). */
	private final class Csv implements HistoryCsv
	{
		@Override
		public String unavailableReason(Kind kind)
		{
			return runtimes.get() == null ? "2.0 isn't running" : null;
		}

		@Override
		public int write(Kind kind, String account, TimeRange range, Writer out) throws IOException
		{
			V2Runtime r = running();
			List<String> hashes = new ArrayList<>();
			if (account == null)
			{
				for (AccountRef a : directory.accounts())
				{
					if (r.upgraded(a.getId()))
					{
						hashes.add(a.getId());
					}
				}
			}
			else
			{
				String hash = directory.hashOf(account);
				if (hash == null || !r.upgraded(hash))
				{
					throw new IllegalStateException(NOT_RECORDED);
				}
				hashes.add(hash);
			}
			CsvExporter.Kind k = kind == Kind.FILLS ? CsvExporter.Kind.FILLS
				: kind == Kind.TRANSACTIONS ? CsvExporter.Kind.TRANSACTIONS : CsvExporter.Kind.TRADES;
			Long from = range == null || range.getFrom().equals(Instant.EPOCH) ? null : range.getFrom().toEpochMilli();
			Long to = range == null || range.isOpenEnded() ? null : range.getTo().toEpochMilli();
			int rows = 0;
			boolean header = true;
			for (String hash : hashes)
			{
				java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
				try
				{
					rows += r.exportCsv(hash, k, from, to, buf).join();
				}
				catch (java.util.concurrent.CompletionException e)
				{
					throw new IOException("couldn't export " + directory.displayName(hash), e.getCause());
				}
				String text = new String(buf.toByteArray(), StandardCharsets.UTF_8);
				if (!header)
				{
					int nl = text.indexOf("\r\n");
					text = nl < 0 ? "" : text.substring(nl + 2);
				}
				out.write(text);
				header = false;
			}
			if (header)
			{
				// no account: the header alone

				out.write(String.join(",", CsvExporter.columns(k)) + "\r\n");
			}
			return rows;
		}
	}
}
