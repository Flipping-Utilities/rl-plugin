package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.data.AnonymisedHistoryExport;
import com.flippingutilities.v2.data.DataModel;
import com.flippingutilities.v2.data.HistoryCsv;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.ui.UiFormat;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.runelite.client.util.Filepath;

/**
 * The Data screen over 2.0 (W9 × W3): the upgrade state and its optional review, the frozen 1.x file and the escape
 * hatch ("write my 2.0 trades into it"), per account. Everything else (CSV, backup, groups, rules, delete) is the 1.x
 * model's until those streams land; deleting an upgraded account is refused (its ledger would stay behind).
 * <p>
 * Off the EDT except {@link #accounts} and the status getters, which only read the runtime's status map.
 */
public final class LedgerDataModel implements DataModel
{
	private final DataModel v1;
	private final Supplier<V2Runtime> runtimes;
	private final Function<String, CompletableFuture<Boolean>> review;
	private final Consumer<String> openSetup;

	/**
	 * @param review "Review…" for an account hash ({@link V2Runtime#review}: its numbers are computed in the background)
	 * @param openSetup opens the setup window on an account hash (it shows progress until the numbers are ready)
	 */
	public LedgerDataModel(DataModel v1, Supplier<V2Runtime> runtimes, Function<String, CompletableFuture<Boolean>> review,
		Consumer<String> openSetup)
	{
		this.v1 = v1;
		this.runtimes = runtimes;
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
		return v1.accounts();
	}

	@Override
	public Migration migration(Account account)
	{
		MigrationStatus s = status(account);
		if (s == null)
		{
			return v1.migration(account);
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
			return v1.v1File(account);
		}
		long[] t = runtimes.get().v1Times(s.getAccountHash()).join();
		Instant written = t == null || t[0] == 0 ? null : Instant.ofEpochMilli(t[0]);
		Instant frozen = t == null || t[1] == 0 ? null : Instant.ofEpochMilli(t[1]);
		if (s.getV1File() == null)
		{
			return new V1File(V1File.State.NONE, account.name + ".json", written, null);
		}
		return new V1File(V1File.State.FROZEN, s.getV1File(), written, frozen);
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
		return v1.groups();
	}

	@Override
	public GroupPreview previewGroupChange(Account account, String groupId)
	{
		return v1.previewGroupChange(account, groupId);
	}

	@Override
	public void applyGroupChange(Account account, String groupId)
	{
		v1.applyGroupChange(account, groupId);
	}

	@Override
	public List<Rule> rules(Account account)
	{
		return v1.rules(account);
	}

	@Override
	public void turnOffRule(Account account, Rule rule)
	{
		v1.turnOffRule(account, rule);
	}

	@Override
	public HistoryCsv csv()
	{
		return v1.csv();
	}

	@Override
	public String backupUnavailableReason()
	{
		return v1.backupUnavailableReason();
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
		return account != null && upgradedHash(account) != null ? null : v1.backupUnavailableReason(account);
	}

	@Override
	public void backup(Account account, Filepath file) throws Exception
	{
		String hash = upgradedHash(account);
		if (hash == null)
		{
			v1.backup(account, file);
			return;
		}
		runtimes.get().backupTo(hash, file).join();
	}

	@Override
	public String restorePreview(Account account, Filepath file) throws Exception
	{
		String hash = upgradedHash(account);
		if (hash == null)
		{
			return v1.restorePreview(account, file);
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
			return v1.restore(account, file);
		}
		com.flippingutilities.v2.storage.export.BackupService.Summary s = runtimes.get().restoreFrom(hash, file).join();
		return new RestoreReport(s.lines, 0, 0);
	}

	@Override
	public void copyV1File(Account account, Filepath target) throws Exception
	{
		v1.copyV1File(account, target);
	}

	@Override
	public AnonymisedHistoryExport.Summary exportAnonymised(Filepath file) throws Exception
	{
		return v1.exportAnonymised(file);
	}

	@Override
	public String deleteBlockedReason(Account account)
	{
		MigrationStatus s = status(account);
		if (s != null && s.isUpgraded())
		{
			return "2.0 keeps this account's ledger; deleting an upgraded account comes with the 2.0 storage tools";
		}
		return v1.deleteBlockedReason(account);
	}

	@Override
	public void delete(Account account) throws Exception
	{
		if (deleteBlockedReason(account) != null)
		{
			throw new IllegalStateException(deleteBlockedReason(account));
		}
		v1.delete(account);
	}

	@Override
	public String buildLabel()
	{
		return v1.buildLabel();
	}
}
