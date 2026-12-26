package com.flippingutilities.v2.ui.sample;

import com.flippingutilities.v2.ui.model.CloudSnapshot;
import com.flippingutilities.v2.ui.model.CloudSource;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

/** An osrs.cloud account in memory: the buttons change what shows as the plugin would. */
public final class SampleCloud implements CloudSource
{
	public final List<String> calls = new ArrayList<>();
	private final long now;
	private CloudSnapshot shown = CloudSnapshot.builder().shareOffers(true).build();
	private long version;

	public SampleCloud(long now)
	{
		this.now = now;
	}

	public SampleCloud set(UnaryOperator<CloudSnapshot.CloudSnapshotBuilder> change)
	{
		shown = change.apply(shown.toBuilder()).build();
		version++;
		return this;
	}

	/** Signed in, and the sync in this state. */
	public SampleCloud signedIn(CloudSnapshot.Sync sync)
	{
		return set(b -> b.signIn(CloudSnapshot.SignIn.SIGNED_IN).problem(null).userName("Novi").syncTrades(sync != CloudSnapshot.Sync.OFF)
			.sync(sync).syncedAt(sync == CloudSnapshot.Sync.SYNCED ? now - 2 * 60_000 : 0).nextAt(now + 6 * 60_000));
	}

	/** Two accounts, and a file nobody knows the account of. */
	public SampleCloud accounts()
	{
		return set(b -> b.accounts(java.util.Arrays.asList(new CloudSnapshot.Account("11", "Novitas", true, null),
			new CloudSnapshot.Account("22", "Old main", true, null))).unknownFiles(java.util.Collections.singletonList("Zezima")));
	}

	/** "Old main" went off by itself: Novitas has its history. */
	public SampleCloud sameHistory()
	{
		return accounts().signedIn(CloudSnapshot.Sync.SYNCED).set(b -> b.accounts(java.util.Arrays.asList(
			new CloudSnapshot.Account("11", "Novitas", true, null), new CloudSnapshot.Account("22", "Old main", false, null, "Novitas")))
			.unknownFiles(java.util.Collections.emptyList()));
	}

	/** "Old main" isn't on osrs.cloud any more. */
	public SampleCloud gone(CloudSnapshot.Gone why)
	{
		return accounts().signedIn(CloudSnapshot.Sync.SYNCED).set(b -> b.accounts(java.util.Arrays.asList(
			new CloudSnapshot.Account("11", "Novitas", true, null), new CloudSnapshot.Account("22", "Old main", true, why)))
			.unknownFiles(java.util.Collections.emptyList()));
	}

	public SampleCloud sameTrades(com.flippingutilities.v2.sync.SyncV2Status.Shared.Why first, com.flippingutilities.v2.sync.SyncV2Status.Shared.Why second)
	{
		java.util.Map<String, CloudSnapshot.Shared> with = new java.util.TreeMap<>();
		with.put("11", new CloudSnapshot.Shared("Old main", first));
		with.put("22", new CloudSnapshot.Shared("Novitas", second));
		return gone(null).set(b -> b.sharedWith(with));
	}

	@Override
	public void sendAgain(String accountId)
	{
		calls.add("again " + accountId);
		gone(null).set(b -> b.sync(CloudSnapshot.Sync.STARTING));
	}

	public SampleCloud withCode()
	{
		return set(b -> b.signIn(CloudSnapshot.SignIn.CODE).code("WXYZ-2345").codeExpiresAt(now + 10 * 60_000).problem(null));
	}

	@Override
	public CloudSnapshot cloud()
	{
		return shown;
	}

	@Override
	public long version()
	{
		return version;
	}

	@Override
	public void signIn()
	{
		calls.add("signIn");
		set(b -> b.signIn(CloudSnapshot.SignIn.STARTING).problem(null));
	}

	@Override
	public void openSignInPage()
	{
		calls.add("openSignInPage");
	}

	@Override
	public void cancelSignIn()
	{
		calls.add("cancelSignIn");
		set(b -> b.signIn(CloudSnapshot.SignIn.SIGNED_OUT));
	}

	@Override
	public void signOut()
	{
		calls.add("signOut");
		set(b -> b.signIn(CloudSnapshot.SignIn.SIGNED_OUT));
	}

	@Override
	public void syncNow()
	{
		calls.add("syncNow");
	}

	@Override
	public void sync(String accountId, boolean on)
	{
		calls.add(accountId + "=" + on);
		set(b -> b.accounts(shown.getAccounts().stream().map(a -> a.getId().equals(accountId)
			? new CloudSnapshot.Account(a.getId(), a.getName(), on, null) : a).collect(java.util.stream.Collectors.toList())));
	}

	@Override
	public void set(Option option, boolean on)
	{
		calls.add(option + "=" + on);
		set(b -> option == Option.SYNC_TRADES ? b.syncTrades(on).sync(on ? CloudSnapshot.Sync.STARTING : CloudSnapshot.Sync.OFF)
			: option == Option.SHARE_OFFERS ? b.shareOffers(on) : option == Option.CLOUD_PRICES ? b.cloudPrices(on) : b.healthReport(on));
	}
}
