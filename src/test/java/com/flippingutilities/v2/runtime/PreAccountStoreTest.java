package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.fills.OfferSeen;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

/** {@link PreAccountStore}: what another client claimed is never handed over again. */
public class PreAccountStoreTest
{
	static TradeRecord snap(long filled, long at)
	{
		return OffersDuringUpgradeTest.partial("p1", 100, filled, at);
	}

	static List<Long> filledOf(List<PreAccountStore.Claimed> claimed)
	{
		List<Long> out = new ArrayList<>();
		for (PreAccountStore.Claimed c : claimed)
		{
			c.waiting.snapshots.forEach(o -> out.add(o.getTrade().getFilledQty()));
		}
		return out;
	}

	/**
	 * Review: the file was rewritten with every snapshot of the session after another client claimed and recorded it,
	 * so the claimer recorded them again (an earlier snapshot of a trade removed in 2.0 since came back as a new trade).
	 */
	@Test
	public void snapshotsAnotherClientClaimedAreNotSavedAgain() throws Exception
	{
		Path dir = Files.createTempDirectory("pre-account");
		Filepath accounts = Filepath.Unchecked.getRooted(dir);
		PreAccountStore mine = new PreAccountStore(accounts, "me", StoreOptions.defaults());
		PreAccountStore writer = new PreAccountStore(accounts, "writer", StoreOptions.defaults());
		long t = 1_797_000_010_000L;
		mine.add("9401", new OfferSeen(snap(50, t), t, t, Quality.LIVE, OfferSeen.Start.RUNNING));
		mine.slots("9401", new ArrayList<>(), t + 1);

		List<PreAccountStore.Claimed> first = writer.claimOthers("9401");
		assertEquals(java.util.Collections.singletonList(50L), filledOf(first));
		for (PreAccountStore.Claimed c : first)
		{
			writer.done("9401", c);
		}

		mine.add("9401", new OfferSeen(snap(80, t + 2), t + 2, t + 2, Quality.LIVE, OfferSeen.Start.RUNNING));
		assertEquals("only what came after the claim", java.util.Collections.singletonList(80L),
			filledOf(writer.claimOthers("9401")));
		PreAccountStore.Waiting own = mine.take("9401");
		assertEquals("both claimed: nothing left to adopt", 0, own.snapshots.size());
		assertEquals("the login slots stay for this client's player", 0, own.slots.size());
		assertEquals(0, own.slotsIndex);
	}
}
