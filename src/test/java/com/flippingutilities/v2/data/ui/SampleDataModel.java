package com.flippingutilities.v2.data.ui;

import com.flippingutilities.utilities.TimeRange;
import com.flippingutilities.v2.data.AnonymisedHistoryExport;
import com.flippingutilities.v2.data.DataModel;
import com.flippingutilities.v2.data.HistoryCsv;
import java.io.Writer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import net.runelite.client.util.Filepath;

/** Fixture data for the Data screen renders: today's build (1.x file only) or a 2.0 account with every section in use. */
class SampleDataModel implements DataModel
{
	final boolean v2;
	final List<String> calls = new ArrayList<>();

	SampleDataModel(boolean v2)
	{
		this.v2 = v2;
	}

	@Override
	public List<Account> accounts()
	{
		return Arrays.asList(
			new Account("111", "Novitas", v2 ? Collections.singletonList("Novitas2") : Collections.emptyList(), true),
			new Account("222", "Pak hem", Collections.emptyList(), false),
			new Account("333", "Alt of Novi", Collections.emptyList(), false));
	}

	@Override
	public Migration migration(Account account)
	{
		return v2
			? new Migration(Migration.State.WAITING_FOR_CONFIRMATION, "Recalculated in the background", "All time 20.5B → 24.3B", true)
			: new Migration(Migration.State.NOT_AVAILABLE, null, null, false);
	}

	@Override
	public void reviewUpgrade(Account account)
	{
		calls.add("review " + account.name);
	}

	@Override
	public String confirmUpgradeUnavailableReason(Account account)
	{
		return v2 ? null : "Comes with the 2.0 storage";
	}

	@Override
	public void confirmUpgrade(Account account)
	{
		calls.add("confirm " + account.name);
	}

	@Override
	public V1File v1File(Account account)
	{
		return new V1File(v2 ? V1File.State.FROZEN : V1File.State.ONLY_STORE, account.name + ".json",
			Instant.parse("2026-12-15T21:04:00Z"), null);
	}

	@Override
	public List<Group> groups()
	{
		return v2
			? Arrays.asList(new Group("g1", "Mains", Arrays.asList("111", "333")), new Group("g2", "Ironmen-free alts", Collections.singletonList("222")))
			: Collections.emptyList();
	}

	@Override
	public GroupPreview previewGroupChange(Account account, String groupId)
	{
		return v2 ? new GroupPreview(true, "Moving Pak hem into Mains recalculates 41 sales: all time 3.10B → 3.21B (+112M).")
			: new GroupPreview(false, "The preview needs the 2.0 ledger; nothing was changed");
	}

	@Override
	public void applyGroupChange(Account account, String groupId)
	{
		calls.add("group " + account.name + " " + groupId);
	}

	@Override
	public List<Rule> rules(Account account)
	{
		return v2
			? Arrays.asList(new Rule("r1", "Twisted bow: always Kept", Instant.parse("2026-11-02T10:00:00Z")),
				new Rule("r2", "Zulrah's scales: made into Toxic blowpipe", Instant.parse("2026-12-01T10:00:00Z")),
				new Rule("r3", "Sales with a missing buy of Nature rune: no profit", null))
			: Collections.emptyList();
	}

	@Override
	public void turnOffRule(Account account, Rule rule)
	{
		calls.add("rule off " + rule.id);
	}

	@Override
	public HistoryCsv csv()
	{
		return new HistoryCsv()
		{
			@Override
			public String unavailableReason(Kind kind)
			{
				return !v2 && kind == Kind.FILLS ? "Fills are recorded from 2.0 on" : null;
			}

			@Override
			public int write(Kind kind, String account, TimeRange range, Writer out)
			{
				return 0;
			}
		};
	}

	@Override
	public String backupUnavailableReason()
	{
		return v2 ? null : "Comes with the 2.0 storage";
	}

	@Override
	public void backup(Account account, Filepath file)
	{
		calls.add("backup");
	}

	@Override
	public RestoreReport restore(Account account, Filepath file)
	{
		return new RestoreReport(10, 2, 0);
	}

	@Override
	public AnonymisedHistoryExport.Summary exportAnonymised(Filepath file)
	{
		return new AnonymisedHistoryExport.Summary();
	}

	@Override
	public String deleteBlockedReason(Account account)
	{
		return account.loggedIn ? "You can't delete the account you're logged in on" : null;
	}

	@Override
	public void delete(Account account)
	{
		calls.add("delete " + account.name);
	}

	@Override
	public String buildLabel()
	{
		return v2 ? "2.0.0-beta.3 (beta)" : "1.4.1 (release)";
	}
}
