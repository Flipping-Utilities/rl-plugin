package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.storage.fills.OfferSeen;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

/**
 * WP1 review: when 2.0 couldn't start, a session's offers are kept in {@code accounts/.pending} ({@link PendingRecorder})
 * and the next start records them exactly once (1.x no longer writes its file, so nothing else keeps them).
 */
public class PendingRecorderTest extends MultiClientFixture
{
	static final String A = "9301";

	@Test
	public void offersOfASessionWithoutTheRuntimeAreRecordedAtTheNextStart() throws Exception
	{
		OffersDuringUpgradeTest.STARTED.put("kept", 1_797_000_005_000L);
		String name = seed(401, 10, A);
		Client first = client();
		awaitUpgraded(first, name);
		close(first);

		// a session where 2.0 didn't start
		PendingRecorder kept = new PendingRecorder(Filepath.Unchecked.getRooted(root));
		now.addAndGet(10_000);
		kept.observe(A, new OfferSeen(OffersDuringUpgradeTest.partial("kept", 10, 4, now.get()), now.get(), now.get(), Quality.LIVE, OfferSeen.Start.RUNNING));
		now.addAndGet(10_000);
		kept.observe(A, new OfferSeen(OffersDuringUpgradeTest.partial("kept", 10, 10, now.get()), now.get(), now.get(), Quality.LIVE, OfferSeen.Start.RUNNING));
		kept.close();

		Client next = client();
		next.rt.onLogin(A, name, now.get());
		await("recorded", () ->
		{
			settle();
			return Long.valueOf(10).equals(filled(next.rt, A).get("kept"));
		});
		next.rt.onLogout(A);
		next.rt.read(() -> null).join();
		settle();
		assertEquals("once", Long.valueOf(10), filled(next.rt, A).get("kept"));
		close(next);
		Client again = client();
		settle();
		assertEquals("once after a restart", Long.valueOf(10), filled(again.rt, A).get("kept"));
	}

	/**
	 * The writer records another client's waiting offers for an account nobody plays here in a moment under the player
	 * lease: that isn't a logout, and the account's last logout stays (it starts the next login's offline fill range).
	 */
	@Test
	public void foldingWaitingOffersKeepsTheLastLogout() throws Exception
	{
		OffersDuringUpgradeTest.STARTED.put("kept", 1_797_000_005_000L);
		String name = seed(402, 10, A);
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin(A, name, now.get());
		now.addAndGet(10_000);
		long loggedOut = now.get();
		w.rt.onLogout(A);
		w.rt.read(() -> null).join();
		assertEquals(loggedOut, (long) w.rt.read(() -> w.rt.accountRuntime(A).lastLogoutAt()).join());

		now.addAndGet(60_000);
		PendingRecorder kept = new PendingRecorder(Filepath.Unchecked.getRooted(root));
		kept.observe(A, new OfferSeen(OffersDuringUpgradeTest.partial("kept", 10, 10, now.get()), now.get(), now.get(), Quality.LIVE, OfferSeen.Start.RUNNING));
		kept.close();
		now.addAndGet(60_000);
		await("folded by the writer", () ->
		{
			settle();
			return Long.valueOf(10).equals(filled(w.rt, A).get("kept"));
		});
		assertEquals("not a logout", loggedOut, (long) w.rt.read(() -> w.rt.accountRuntime(A).lastLogoutAt()).join());
	}
}
