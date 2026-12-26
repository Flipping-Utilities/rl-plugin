package com.flippingutilities.v2.ui.sample;

import com.flippingutilities.v2.data.DataPeriod;
import com.flippingutilities.v2.storage.export.CsvExporter;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.DataSnapshot;
import com.flippingutilities.v2.ui.model.DataSource;
import com.flippingutilities.v2.ui.model.OldNameBack;
import com.flippingutilities.v2.ui.model.RestoreCheck;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import net.runelite.client.util.Filepath;

/** The Data page's files in memory: Novitas (logged in) and Pak hem, both upgraded from 1.x; deleting moves one aside. */
public final class SampleData implements DataSource
{
	private static final long DAY = 86_400_000L;

	public final List<String> calls = new ArrayList<>();
	private final long now;
	private final List<AccountRef> accounts = new ArrayList<>(Arrays.asList(
		new AccountRef(SampleSidebarData.NOVITAS, "Novitas", new ArrayList<>(), true),
		new AccountRef(SampleSidebarData.PAK_HEM, "Pak hem", new ArrayList<>(), false)));
	private final List<DataSnapshot.Deleted> deleted = new ArrayList<>();
	public boolean running = true;
	public boolean recorded = true;
	public boolean backups = true;
	public DataSnapshot.V1 v1 = DataSnapshot.V1.KEPT;
	/** The old name Novitas' and Pak hem's history came from, and those that wait. */
	public String oldName;
	/** What {@link #checkGiveBack} says. */
	public OldNameBack back = new OldNameBack(null, 1_234, 56, 0, 0);
	public List<DataSnapshot.OldName> oldNames = new ArrayList<>();
	/** What {@link #check} says; null: 14 offers came since. */
	public RestoreCheck check;

	public SampleData(long now)
	{
		this.now = now;
	}

	public static Filepath file(String name)
	{
		return Filepath.Unchecked.getRooted(Paths.get("sample")).joinSegment(name);
	}

	public static DataSnapshot.OldName oldName(String name, int offers, int first, int last, long profit)
	{
		return DataSnapshot.OldName.builder().file(name + ".json").name(name).read(true).offers(offers).firstYear(first).lastYear(last).profit(profit).build();
	}

	public SampleData withoutAccounts()
	{
		accounts.clear();
		return this;
	}

	@Override
	public DataSnapshot data(AccountScope scope)
	{
		if (!running)
		{
			return DataSnapshot.builder().build();
		}
		AccountRef one = scope.isAll() ? null : accounts.stream().filter(a -> scope.covers(a.getId())).findFirst().orElse(null);
		return DataSnapshot.builder().running(true)
			.recorded(!recorded ? new ArrayList<>() : accounts.stream().filter(a -> scope.covers(a.getId())).collect(Collectors.toList()))
			.account(one == null ? null : DataSnapshot.Account.builder().ref(one).recorded(recorded)
				.backups(!backups || !recorded ? new ArrayList<>() : Arrays.asList(
					new DataSnapshot.Backup(file("a"), "before-rebuild", now - 2 * DAY - 3 * 3_600_000L),
					new DataSnapshot.Backup(file("b"), "before-upgrade", now - 41 * DAY)))
				.v1(recorded ? v1 : DataSnapshot.V1.ONLY).v1File(one.getDisplayName() + ".json").canReview(recorded)
				.deleteBlocked(one.isLoggedIn() ? "Log out of " + one.getDisplayName() + " first" : null)
				.v1Deletable(v1 == DataSnapshot.V1.KEPT).unsent(unsent)
				.oldName(oldName).oldNames(oldName == null ? oldNames : new ArrayList<>()).build())
			.deleted(new ArrayList<>(deleted)).build();
	}

	/** Trades osrs.cloud doesn't have; null: all of them. */
	public Integer unsent = 0;

	@Override
	public ActionResult backup(AccountScope scope, Filepath file)
	{
		calls.add("backup " + (scope.isAll() ? "all" : scope.getAccountId()) + " " + file.getFileName());
		return ActionResult.done((scope.isAll() ? "2 accounts" : name(scope.getAccountId())) + " backed up to " + file.getFileName(), null);
	}

	private String name(String id)
	{
		return accounts.stream().filter(a -> a.getId().equals(id)).map(AccountRef::getDisplayName).findFirst().orElse(id);
	}

	@Override
	public RestoreCheck check(String accountId, Filepath file)
	{
		calls.add("check " + file.getFileName());
		return check != null ? check : new RestoreCheck(file, null, accountId, name(accountId), now - 2 * DAY - 3 * 3_600_000L, 14);
	}

	@Override
	public ActionResult restore(String accountId, Filepath file)
	{
		calls.add("restore " + accountId + " " + file.getFileName());
		return ActionResult.done(name(accountId) + " restored", () -> calls.add("undo restore"));
	}

	@Override
	public ActionResult spreadsheet(AccountScope scope, CsvExporter.Kind kind, DataPeriod period, Filepath file)
	{
		calls.add("spreadsheet " + (scope.isAll() ? "all" : scope.getAccountId()) + " " + kind + " " + period.name());
		return ActionResult.done("12,480 rows saved to " + file.getFileName(), null);
	}

	@Override
	public ActionResult delete(String accountId, boolean alsoV1File)
	{
		calls.add("delete " + accountId + " " + alsoV1File);
		String name = name(accountId);
		AccountRef gone = accounts.stream().filter(a -> a.getId().equals(accountId)).findFirst().orElseThrow(IllegalStateException::new);
		accounts.remove(gone);
		DataSnapshot.Deleted d = new DataSnapshot.Deleted("k-" + accountId, name, now);
		deleted.add(0, d);
		return ActionResult.done(name + " deleted from this computer", () -> back(d, gone));
	}

	private void back(DataSnapshot.Deleted d, AccountRef a)
	{
		deleted.remove(d);
		accounts.add(a);
	}

	@Override
	public ActionResult bringBack(String key)
	{
		calls.add("bringBack " + key);
		DataSnapshot.Deleted d = deleted.stream().filter(x -> x.getKey().equals(key)).findFirst().orElseThrow(IllegalStateException::new);
		back(d, AccountRef.of(key.substring(2), d.getName()));
		return ActionResult.done(d.getName() + " is back", null);
	}

	@Override
	public ActionResult unpackV1(String accountId)
	{
		calls.add("unpackV1");
		v1 = DataSnapshot.V1.KEPT;
		return ActionResult.done("The 1.x file is back", null);
	}

	@Override
	public ActionResult writeV1(String accountId)
	{
		calls.add("writeV1");
		return ActionResult.done("The 1.x file has your 2.0 trades now", null);
	}

	@Override
	public ActionResult takeOver(String accountId, String file)
	{
		calls.add("takeOver " + accountId + " " + file);
		oldName = file.replace(".json", "");
		return ActionResult.done(oldName + "'s 1.x history is in " + name(accountId) + " now", () -> oldName = null);
	}

	@Override
	public OldNameBack checkGiveBack(String accountId)
	{
		return back;
	}

	@Override
	public ActionResult giveBack(String accountId)
	{
		calls.add("giveBack " + accountId);
		String was = oldName;
		oldName = null;
		return ActionResult.done(was + "'s history waits for its own login again", null);
	}

	@Override
	public ActionResult anonymousCopy(Filepath file)
	{
		calls.add("anonymousCopy");
		return ActionResult.done("2 accounts saved to " + file.getFileName(), null);
	}
}
