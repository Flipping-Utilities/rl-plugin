package com.flippingutilities.v2.data;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.v2.settings.BuildInfo;
import java.io.BufferedWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import net.runelite.client.util.Filepath;

/**
 * The Data screen over today's storage, the 1.x files. The 2.0-only parts (migration, groups, rules, backup) say "not
 * yet" until W1–W3 replace this with their services; see {@link DataModel} for the seams.
 */
public class V1DataModel implements DataModel
{
	static final String NEEDS_STORAGE = "Comes with the 2.0 storage";

	private final FlippingPlugin plugin;
	private final V1HistoryCsv csv;

	public V1DataModel(FlippingPlugin plugin)
	{
		this.plugin = plugin;
		this.csv = new V1HistoryCsv(this::itemsByAccount);
	}

	@Override
	public List<Account> accounts()
	{
		List<Account> out = new ArrayList<>();
		String loggedIn = plugin.getCurrentlyLoggedInAccount();
		for (String name : new TreeSet<>(plugin.getDataHandler().getCurrentAccounts()))
		{
			AccountData data = plugin.getDataHandler().viewAccountData(name);
			String key = data != null && data.getAccountId() != null ? data.getAccountId() : name;
			out.add(new Account(key, name, Collections.emptyList(), name.equals(loggedIn)));
		}
		return out;
	}

	@Override
	public Migration migration(Account account)
	{
		return new Migration(Migration.State.NOT_AVAILABLE, null, null, false);
	}

	@Override
	public void reviewUpgrade(Account account)
	{
		throw new UnsupportedOperationException(NEEDS_STORAGE);
	}

	@Override
	public V1File v1File(Account account)
	{
		AccountData data = plugin.getDataHandler().viewAccountData(account.name);
		return new V1File(V1File.State.ONLY_STORE, account.name + ".json", data == null ? null : data.getLastStoredAt(), null);
	}

	@Override
	public List<Group> groups()
	{
		return Collections.emptyList();
	}

	@Override
	public GroupPreview previewGroupChange(Account account, String groupId)
	{
		return new GroupPreview(false, "The preview needs the 2.0 ledger; nothing was changed");
	}

	@Override
	public void applyGroupChange(Account account, String groupId)
	{
		throw new UnsupportedOperationException(NEEDS_STORAGE);
	}

	@Override
	public List<Rule> rules(Account account)
	{
		return Collections.emptyList();
	}

	@Override
	public void turnOffRule(Account account, Rule rule)
	{
		throw new UnsupportedOperationException(NEEDS_STORAGE);
	}

	/** The 1.x files are by name. */
	@Override
	public String csvAccount(Account account)
	{
		return account.name;
	}

	@Override
	public HistoryCsv csv()
	{
		return csv;
	}

	@Override
	public String backupUnavailableReason()
	{
		return NEEDS_STORAGE;
	}

	@Override
	public void backup(Account account, Filepath file)
	{
		throw new UnsupportedOperationException(NEEDS_STORAGE);
	}

	@Override
	public RestoreReport restore(Account account, Filepath file)
	{
		throw new UnsupportedOperationException(NEEDS_STORAGE);
	}

	@Override
	public void copyV1File(Account account, Filepath target) throws Exception
	{
		// the file as 1.x holds it now
		plugin.getDataHandler().storeData();
		Filepath source = plugin.tradePersister.getDirectory().joinSegment(account.name + ".json");
		if (!source.exists())
		{
			throw new java.io.IOException(account.name + ".json isn't there");
		}
		source.copyTo(target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		if (target.size() != source.size())
		{
			throw new java.io.IOException("the copy of " + account.name + ".json is incomplete");
		}
	}

	@Override
	public AnonymisedHistoryExport.Summary exportAnonymised(Filepath file) throws Exception
	{
		// the files on disk, as written: save pending changes first
		plugin.getDataHandler().storeData();
		List<AnonymisedHistoryExport.Source> sources = new ArrayList<>();
		for (String name : new TreeSet<>(plugin.getDataHandler().getCurrentAccounts()))
		{
			sources.add(() -> plugin.tradePersister.openRaw(name));
		}
		try (BufferedWriter out = file.openBufferedWriter())
		{
			return AnonymisedHistoryExport.write(sources, BuildInfo.get().version(), System.currentTimeMillis(), out);
		}
	}

	@Override
	public String deleteBlockedReason(Account account)
	{
		return account.loggedIn ? "You can't delete the account you're logged in on" : null;
	}

	@Override
	public void delete(Account account)
	{
		plugin.deleteAccount(account.name);
	}

	@Override
	public String buildLabel()
	{
		return BuildInfo.get().toString();
	}

	/** Account name to a copy of its items, for the CSV export (read off the EDT). */
	private Map<String, List<FlippingItem>> itemsByAccount()
	{
		Map<String, List<FlippingItem>> out = new LinkedHashMap<>();
		for (String name : new TreeSet<>(plugin.getDataHandler().getCurrentAccounts()))
		{
			AccountData data = plugin.getDataHandler().viewAccountData(name);
			if (data != null)
			{
				out.put(name, new ArrayList<>(data.getTrades()));
			}
		}
		return out;
	}
}
