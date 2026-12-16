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
 * The Data screen over 2.0 (W9 × W3): the upgrade state and Redo setup, the 1.x file's dual-write and "keep it
 * updated again", per account. Everything else (CSV, backup, groups, rules, delete) is the 1.x model's until those
 * streams land; deleting an upgraded account is refused (its ledger would stay behind).
 * <p>
 * Off the EDT except {@link #accounts} and the status getters, which only read the runtime's status map.
 */
public final class LedgerDataModel implements DataModel
{
	private final DataModel v1;
	private final Supplier<V2Runtime> runtimes;
	private final Function<String, CompletableFuture<Boolean>> redo;
	private final Consumer<String> openSetup;

	/**
	 * @param redo "Redo setup" for an account hash (the plugin pauses offers around it)
	 * @param openSetup opens the setup window on an account hash (called once the redo prepared it)
	 */
	public LedgerDataModel(DataModel v1, Supplier<V2Runtime> runtimes, Function<String, CompletableFuture<Boolean>> redo,
		Consumer<String> openSetup)
	{
		this.v1 = v1;
		this.runtimes = runtimes;
		this.redo = redo;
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
		String detail = s.isUpgraded() && s.getMode() != null
			? "All time " + UiFormat.gp(s.getV1AllTime()) + " → " + UiFormat.gp(s.getV2AllTime()) : null;
		String choice = s.getMode() == null ? null : s.getMode().label();
		switch (s.getState())
		{
			case MIGRATED:
				return new Migration(Migration.State.WAITING_FOR_CONFIRMATION, choice, detail, true);
			case CONFIRMED:
				return new Migration(Migration.State.CONFIRMED, choice, detail, true);
			case WIZARD:
				return new Migration(Migration.State.NEEDS_SETUP, null, null, false);
			case FAILED:
				return new Migration(Migration.State.FAILED, null, s.getError(), false);
			default:
				return new Migration(Migration.State.IN_PROGRESS, null, null, false);
		}
	}

	@Override
	public void redoSetup(Account account)
	{
		MigrationStatus s = status(account);
		if (s == null || !s.isUpgraded() || s.getAccountHash() == null)
		{
			throw new IllegalStateException("This account isn't upgraded");
		}
		if (!Boolean.TRUE.equals(redo.apply(s.getAccountHash()).join()))
		{
			throw new IllegalStateException("Couldn't start over: another client may be running this account");
		}
		openSetup.accept(s.getAccountHash());
	}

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
		Instant stopped = t == null || t[1] == 0 ? null : Instant.ofEpochMilli(t[1]);
		String file = s.getV1File() != null ? s.getV1File() : account.name + ".json";
		if (s.getState() == MigrationStatus.State.CONFIRMED)
		{
			return new V1File(V1File.State.STOPPED, file, written, stopped);
		}
		return new V1File(V1File.State.DUAL_WRITE, file, written, null);
	}

	@Override
	public String keepV1UpdatedUnavailableReason(Account account)
	{
		MigrationStatus s = status(account);
		return s != null && s.getState() == MigrationStatus.State.CONFIRMED ? null : "Only after you confirmed the upgrade";
	}

	@Override
	public void keepV1Updated(Account account)
	{
		MigrationStatus s = status(account);
		if (s == null || s.getAccountHash() == null || !runtimes.get().keepV1Updated(s.getAccountHash()).join())
		{
			throw new IllegalStateException("Couldn't turn it back on: another client may be running this account");
		}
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

	@Override
	public void backup(Account account, Filepath file) throws Exception
	{
		v1.backup(account, file);
	}

	@Override
	public RestoreReport restore(Account account, Filepath file) throws Exception
	{
		return v1.restore(account, file);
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
