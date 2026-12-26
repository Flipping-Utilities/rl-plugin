package com.flippingutilities.v2.runtime;

import com.flippingutilities.utilities.ClockTime;
import com.flippingutilities.utilities.TimeRange;
import com.flippingutilities.v2.data.AnonymisedHistoryExport;
import com.flippingutilities.v2.data.DataPeriod;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.settings.BuildInfo;
import com.flippingutilities.v2.storage.export.BackupService;
import com.flippingutilities.v2.storage.export.CsvExporter;
import com.flippingutilities.v2.storage.v1.V1Archive;
import com.flippingutilities.v2.storage.v1.V1Files;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.DataSnapshot;
import com.flippingutilities.v2.ui.model.DataSource;
import com.flippingutilities.v2.ui.model.OldNameBack;
import com.flippingutilities.v2.ui.model.RestoreCheck;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The Data page over 2.0: backups ({@link V2Runtime#backupTo}, {@link V2Runtime#restoreFrom}), spreadsheets
 * ({@link CsvExporter}), deleting and bringing back ({@link V2Runtime#deleteAccount}), and the 1.x file. Every method waits
 * for the ledger thread or reads files: the sidebar's own threads call it, never the EDT.
 */
@Slf4j
public final class LedgerDataSource implements DataSource
{
	private static final String NOT_RUNNING = "2.0 isn't running";

	private final Supplier<V2Runtime> runtimes;
	private final AccountDirectory directory;
	private final IntFunction<String> itemNames;

	/** @param itemNames an item's name for the spreadsheet, null when unknown */
	public LedgerDataSource(Supplier<V2Runtime> runtimes, AccountDirectory directory, IntFunction<String> itemNames)
	{
		this.runtimes = runtimes;
		this.directory = directory;
		this.itemNames = itemNames;
	}

	// ------------------------------------------------------------------ what there is

	@Override
	public DataSnapshot data(AccountScope scope)
	{
		V2Runtime r = runtimes.get();
		if (r == null)
		{
			return DataSnapshot.builder().build();
		}
		List<AccountRef> all = directory.accounts();
		AccountRef one = scope.isAll() ? null
			: all.stream().filter(a -> a.getId().equals(scope.getAccountId())).findFirst().orElse(null);
		return DataSnapshot.builder().running(true).recorded(recorded(r, scope)).account(one == null ? null : account(r, one))
			.deleted(deleted(r)).build();
	}

	private List<AccountRef> recorded(V2Runtime r, AccountScope scope)
	{
		return directory.accounts().stream().filter(a -> scope.covers(a.getId()) && r.upgraded(a.getId())).collect(Collectors.toList());
	}

	private DataSnapshot.Account account(V2Runtime r, AccountRef ref)
	{
		MigrationStatus s = r.statusOf(ref.getId());
		boolean recorded = r.upgraded(ref.getId());
		String v1File = s == null ? null : s.getV1File();
		boolean packed = recorded && V1Archive.standsIn(r.profile().gameRoot(), ref.getId());
		boolean there = v1File != null && r.profile().gameRoot().joinSegment(v1File).exists();
		DataSnapshot.V1 v1 = !recorded ? there ? DataSnapshot.V1.ONLY : DataSnapshot.V1.NONE
			: v1File == null ? DataSnapshot.V1.NONE
			: !packed ? there ? DataSnapshot.V1.KEPT : DataSnapshot.V1.NONE
			: there ? DataSnapshot.V1.PACKED_AND_STARTED_AGAIN : DataSnapshot.V1.PACKED;
		return DataSnapshot.Account.builder().ref(ref).recorded(recorded).backups(recorded ? backups(r, ref.getId()) : Collections.emptyList())
			.v1(v1).v1File(v1File == null ? ref.getDisplayName() + ".json" : v1File).canReview(recorded && v1File != null && (there || packed))
			.deleteBlocked(deleteBlocked(r, ref, s)).v1Deletable(recorded && there && !packed).unsent(recorded ? unsent(r, ref.getId()) : null)
			.oldName(recorded && s != null ? s.getTakenFrom() : null)
			.oldNames(recorded && !packed && (s == null || s.getTakenFrom() == null) ? oldNames(r, ref) : Collections.emptyList()).build();
	}

	private List<DataSnapshot.OldName> oldNames(V2Runtime r, AccountRef mine)
	{
		// 1.x's file of a name goes to whoever logs in under it. Where that is another account here, it can still be from this one,
		// which had the name before: nothing in the file tells. It is listed last, and says so
		Set<String> others = directory.accounts().stream().filter(a -> a.getNote() == null && !a.getId().equals(mine.getId()))
			.map(a -> a.getDisplayName().toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
		return r.claimable().stream().filter(c -> !c.getDisplayName().equalsIgnoreCase(mine.getDisplayName()))
			.map(c -> DataSnapshot.OldName.builder().file(c.getFile()).name(c.getDisplayName()).read(c.getOrders() != null).elsewhere(c.isElsewhere())
				.offers(or0(c.getOrders())).firstYear(or0(c.getFirstYear())).lastYear(or0(c.getLastYear()))
				.profit(c.getAllTimeProfit() == null ? 0 : c.getAllTimeProfit()).backup(c.getBackup())
				.taken(others.contains(c.getDisplayName().toLowerCase(Locale.ROOT)))
				.takenOut(c.getNotOf().contains(mine.getId())).build())
			.sorted(Comparator.comparing(DataSnapshot.OldName::isTakenOut).thenComparing(DataSnapshot.OldName::isTaken)
				.thenComparing(DataSnapshot.OldName::getName, String.CASE_INSENSITIVE_ORDER))
			.collect(Collectors.toList());
	}

	private static int or0(Integer n)
	{
		return n == null ? 0 : n;
	}

	private static List<DataSnapshot.Backup> backups(V2Runtime r, String hash)
	{
		try
		{
			return r.automaticBackups(hash).stream().map(b -> new DataSnapshot.Backup(b.getFile(), b.getReason(), b.getAt()))
				.collect(Collectors.toList());
		}
		catch (IOException e)
		{
			log.warn("couldn't list the automatic backups of {}", hash, e);
			return Collections.emptyList();
		}
	}

	private static List<DataSnapshot.Deleted> deleted(V2Runtime r)
	{
		try
		{
			// an account that has a history here again can't come back over it: its backup is in that account's list
			return r.deletedAccounts().stream().filter(d -> d.getHash() == null || !r.upgraded(d.getHash()))
				.map(d -> new DataSnapshot.Deleted(d.getKey(), d.getName(), d.getAt())).collect(Collectors.toList());
		}
		catch (IOException e)
		{
			log.warn("couldn't list the deleted accounts", e);
			return Collections.emptyList();
		}
	}

	private static Integer unsent(V2Runtime r, String hash)
	{
		int n = r.read(() ->
		{
			AccountRuntime a = r.accountRuntime(hash);
			return a == null ? -1 : LedgerSync.unsentTrades(a);
		}).join();
		return n < 0 ? null : n;
	}

	private static String deleteBlocked(V2Runtime r, AccountRef a, MigrationStatus s)
	{
		if (a.isLoggedIn())
		{
			return "Log out of " + a.getDisplayName() + " first";
		}
		if (s != null && (s.getState() == MigrationStatus.State.RUNNING || s.getState() == MigrationStatus.State.QUEUED))
		{
			return "Its upgrade is still running";
		}
		return s == null && !r.upgraded(a.getId()) ? "Nothing of it is stored here" : null;
	}

	// ------------------------------------------------------------------ backups

	@Override
	public ActionResult backup(AccountScope scope, Filepath file)
	{
		return doing("backup", r ->
		{
			List<AccountRef> of = recorded(r, scope);
			if (of.isEmpty())
			{
				return ActionResult.failed("Nothing to back up yet");
			}
			r.backupTo(ids(of), file).join();
			return ActionResult.done((of.size() == 1 ? of.get(0).getDisplayName() : of.size() + " accounts") + " backed up to "
				+ file.getFileName(), null);
		});
	}

	private static List<String> ids(List<AccountRef> accounts)
	{
		return accounts.stream().map(AccountRef::getId).collect(Collectors.toList());
	}

	@Override
	public RestoreCheck check(String accountId, Filepath file)
	{
		V2Runtime r = runtimes.get();
		String name = directory.displayName(accountId);
		if (r == null || !r.upgraded(accountId))
		{
			return RestoreCheck.refused(r == null ? NOT_RUNNING : name + " isn't set up in 2.0 yet");
		}
		try
		{
			BackupService.Summary s = V2Runtime.inspectBackup(file);
			if (!s.accounts.contains(accountId))
			{
				return RestoreCheck.refused(s.accounts.isEmpty() ? "This file has no account in it"
					: "This backup is of " + otherNames(s.accounts) + ", not " + name);
			}
			int since = s.backedUpAt <= 0 ? 0
				: (int) r.recentTrades(accountId, s.backedUpAt).join().stream().filter(t -> !t.isDeleted() && t.getFilledQty() > 0).count();
			return new RestoreCheck(file, null, accountId, name, s.backedUpAt, since);
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("the backup {} can't be read", file.getFileName(), e);
			return RestoreCheck.refused(file.getFileName() + " isn't a complete backup");
		}
	}

	private String otherNames(List<String> hashes)
	{
		List<String> known = hashes.stream().map(h -> directory.displayName(h).equals(h) ? null : directory.displayName(h))
			.filter(java.util.Objects::nonNull).collect(Collectors.toList());
		return known.size() == hashes.size() && known.size() <= 2 ? String.join(" and ", known)
			: hashes.size() == 1 ? "another account" : hashes.size() + " other accounts";
	}

	@Override
	public ActionResult restore(String accountId, Filepath file)
	{
		return doing("restore", r ->
		{
			BackupService.Summary s = r.restoreFrom(accountId, file).join();
			Filepath before = s.before;
			return ActionResult.done(directory.displayName(accountId) + " restored" + (s.backedUpAt > 0 ? " to "
				+ ClockTime.dayAndTime(s.backedUpAt, ZoneId.systemDefault()) : "")
				+ (before == null ? ". No undo this time: the history before it couldn't be read" : ""), before == null ? null
				: () -> undoing(() -> running().restoreFrom(accountId, before).join()));
		});
	}

	// ------------------------------------------------------------------ spreadsheet

	@Override
	public ActionResult spreadsheet(AccountScope scope, CsvExporter.Kind kind, DataPeriod period, Filepath file)
	{
		return doing("spreadsheet", r ->
		{
			TimeRange range = period.range(Instant.now(), ZoneId.systemDefault());
			Long from = range.getFrom().equals(Instant.EPOCH) ? null : range.getFrom().toEpochMilli();
			Long to = range.isOpenEnded() ? null : range.getTo().toEpochMilli();
			int rows = 0;
			boolean header = true;
			try (OutputStream out = file.openOutputStream())
			{
				for (AccountRef a : recorded(r, scope))
				{
					rows += r.exportCsv(a.getId(), kind, from, to, new CsvExporter.Extra(header, a.getDisplayName(), itemNames), out).join();
					header = false;
				}
			}
			return header ? ActionResult.failed("Nothing to save yet")
				: ActionResult.done(UiFormat.exact(rows) + " row" + (rows == 1 ? "" : "s") + " saved to " + file.getFileName(), null);
		});
	}

	// ------------------------------------------------------------------ delete

	@Override
	public ActionResult delete(String accountId, boolean alsoV1File)
	{
		return doing("delete", r ->
		{
			AccountRef a = directory.accounts().stream().filter(x -> x.getId().equals(accountId)).findFirst().orElse(null);
			MigrationStatus s = r.statusOf(accountId);
			String why = a == null ? "It isn't here any more" : deleteBlocked(r, a, s);
			if (why != null)
			{
				return ActionResult.failed(why);
			}
			// not upgraded yet: it only has its 1.x file, and goes by that name
			String id = r.upgraded(accountId) || s == null ? accountId : s.getV1File();
			String key = r.deleteAccount(id, alsoV1File).join();
			boolean stays = alsoV1File && s != null && s.getV1File() != null && r.profile().gameRoot().joinSegment(s.getV1File()).exists();
			return ActionResult.done(a.getDisplayName() + " deleted from this computer"
				+ (stays ? ". " + s.getV1File() + " stays: another program uses it" : ""),
				key == null ? null : () -> undoing(() -> running().bringBack(key).join()));
		});
	}

	@Override
	public ActionResult bringBack(String key)
	{
		return doing("bring back", r ->
		{
			String name = r.deletedAccounts().stream().filter(d -> d.getKey().equals(key)).map(DeletedAccounts.Deleted::getName)
				.findFirst().orElse("It");
			r.bringBack(key).join();
			return ActionResult.done(name + " is back", null);
		});
	}

	// ------------------------------------------------------------------ the 1.x file

	@Override
	public ActionResult unpackV1(String accountId)
	{
		return doing("put the 1.x file back", r ->
		{
			r.putV1Back(accountId).join();
			return ActionResult.done("The 1.x file is back", null);
		});
	}

	@Override
	public ActionResult writeV1(String accountId)
	{
		return doing("write the 1.x file", r ->
		{
			V2Runtime.V1CopyResult w = r.writeV1Copy(accountId).join();
			return w.getWritten() == 0 ? ActionResult.failed(w.getSkipped().isEmpty() ? "Nothing was written" : w.getSkipped().get(0))
				: ActionResult.done("The 1.x file has your 2.0 trades now", null);
		});
	}

	// ------------------------------------------------------------------ a history under an old name

	@Override
	public ActionResult takeOver(String accountId, String file)
	{
		return doing("take over " + file, r ->
		{
			String name = name(accountId);
			String old = r.claimable().stream().filter(c -> c.getFile().equals(file)).map(Claims.Claimable::getDisplayName).findFirst()
				.orElse(file.replaceFirst("\\.json$", ""));
			r.claim(file, accountId, name).join();
			int out = r.leftOutOfClaim(accountId).join();
			return ActionResult.done(old + "'s 1.x history is in " + name + " now" + (out == 0 ? "" : ", without "
				+ (out == 1 ? "1 trade" : String.format(Locale.US, "%,d", out) + " trades") + " that another account here already has"),
				() -> undoing(() -> running().unclaim(accountId).join()));
		});
	}

	@Override
	public OldNameBack checkGiveBack(String accountId)
	{
		V2Runtime r = runtimes.get();
		if (r == null)
		{
			return OldNameBack.refused(NOT_RUNNING);
		}
		try
		{
			Claims.Back b = r.unclaimPreview(accountId).join();
			return new OldNameBack(null, b.getTrades(), b.getStaying(), b.getChoices(), b.getSentBefore());
		}
		catch (RuntimeException e)
		{
			log.warn("what taking the old history out would do can't be told", e);
			return OldNameBack.refused(reason(e));
		}
	}

	@Override
	public ActionResult giveBack(String accountId)
	{
		return doing("give a history back", r ->
		{
			MigrationStatus s = r.statusOf(accountId);
			String old = s == null || s.getTakenFrom() == null ? "It" : s.getTakenFrom() + "'s history";
			r.unclaim(accountId).join();
			return ActionResult.done(old + " waits for its own login again", null);
		});
	}

	private String name(String accountId)
	{
		return directory.accounts().stream().filter(a -> a.getId().equals(accountId)).map(AccountRef::getDisplayName).findFirst().orElse(null);
	}

	/** Every 1.x account file as 1.x wrote it (the developers' test corpus is made of those), the packed ones included. */
	@Override
	public ActionResult anonymousCopy(Filepath file)
	{
		return doing("anonymous copy", r ->
		{
			Filepath root = r.profile().gameRoot();
			List<AnonymisedHistoryExport.Source> sources = new ArrayList<>();
			for (V1Files.Candidate c : V1Files.scan(r.profile()))
			{
				sources.add(root.joinSegment(c.getFile())::openBufferedReader);
			}
			r.v1FilesByAccount().forEach((hash, name) ->
			{
				if (V1Archive.standsIn(root, hash))
				{
					sources.add(() -> new BufferedReader(new InputStreamReader(V1Archive.source(root, hash, name).open(), StandardCharsets.UTF_8)));
				}
			});
			try (BufferedWriter out = file.openBufferedWriter())
			{
				AnonymisedHistoryExport.Summary s = AnonymisedHistoryExport.write(sources, BuildInfo.get().version(),
					System.currentTimeMillis(), out);
				return ActionResult.done(s.accounts + " account" + (s.accounts == 1 ? "" : "s") + " saved to " + file.getFileName()
					+ (s.failedAccounts > 0 ? "; " + s.failedAccounts + " couldn't be read" : ""), null);
			}
		});
	}

	// ------------------------------------------------------------------

	private interface Work
	{
		ActionResult run(V2Runtime r) throws IOException;
	}

	private V2Runtime running()
	{
		V2Runtime r = runtimes.get();
		if (r == null)
		{
			throw new IllegalStateException(NOT_RUNNING);
		}
		return r;
	}

	/** Runs an action; a refusal ({@link IllegalStateException}) and a file error say what they are, anything else only that it failed. */
	private ActionResult doing(String what, Work work)
	{
		try
		{
			return work.run(running());
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("data page: {} failed", what, e);
			return ActionResult.failed(reason(e));
		}
	}

	/** An undo's failure reaches the toast through its message. */
	private static void undoing(Runnable undo)
	{
		try
		{
			undo.run();
		}
		catch (RuntimeException e)
		{
			throw new IllegalStateException(reason(e), e);
		}
	}

	private static String reason(Throwable e)
	{
		Throwable cause = e;
		while ((cause instanceof CompletionException || cause instanceof java.io.UncheckedIOException) && cause.getCause() != null)
		{
			cause = cause.getCause();
		}
		if (cause instanceof IllegalStateException && cause.getMessage() != null)
		{
			return cause.getMessage();
		}
		return cause instanceof java.nio.file.AccessDeniedException ? "RuneLite may not write there"
			: cause instanceof IOException ? "The file couldn't be written or read" : "That didn't work. Nothing was changed";
	}
}
