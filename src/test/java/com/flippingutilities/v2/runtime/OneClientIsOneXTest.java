package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.Quality;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * WP1: a 2.0 client next to a client running the Plugin Hub release on one profile ({@link V1ClientSim}). 2.0 never
 * writes a v1 file, so the 1.x client never reloads and drops an offer because of it; everything 1.x saves is imported
 * once; a 1.x save of a frozen file (without 2.0's trades) is no deletion; a one-time notice offers the escape hatch.
 */
public class OneClientIsOneXTest extends MultiClientFixture
{
	static final String A = "9301", B = "9302";

	@Test
	public void bothClientsKeepEverythingAndTheFilesStayFrozen() throws Exception
	{
		String nameA = seed(501, 10, A);
		String nameB = seed(502, 10, B);
		Client w = client();
		awaitUpgraded(w, nameA);
		awaitUpgraded(w, nameB);
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);

		// at the same time: 2.0 plays A, 1.x plays B
		w.rt.onLogin(A, nameA, now.get());
		hub.login(nameB);
		for (int i = 0; i < 5; i++)
		{
			now.addAndGet(30_000);
			w.rt.observe(A, trade("a" + i, i % 2 == 0, 3, 27_000 + i, now.get()), now.get(), now.get(), Quality.LIVE);
			hub.place(1333, i % 2 == 0, 4, 9_000 + i, 4, now.get());
			if (i == 2)
			{
				hub.save(); // the periodic save
			}
			w.rt.checkV1Soon();
			w.rt.syncNow().join();
			hub.watch();
		}
		hub.logout();
		hub.watch();
		w.rt.onLogout(A);
		w.rt.read(() -> null).join();
		w.rt.checkV1Soon();
		settle();

		// then they swap: 1.x plays A from its frozen file, 2.0 plays B
		hub.login(nameA);
		w.rt.onLogin(B, nameB, now.get());
		now.addAndGet(30_000);
		V1ClientSim.Order onA = hub.place(1333, false, 6, 9_900, 6, now.get());
		w.rt.observe(B, trade("b-2", true, 2, 18_000, now.get()), now.get(), now.get(), Quality.LIVE);
		hub.logout();
		hub.watch();
		w.rt.onLogout(B);
		w.rt.read(() -> null).join();
		w.rt.checkV1Soon();
		settle();

		assertEquals("1.x never reloads a file 2.0 wrote", 0, hub.droppedBy2);
		assertEquals(0, hub.droppedByReload);
		Map<String, Long> fa = filled(w.rt, A);
		Map<String, Long> fb = filled(w.rt, B);
		for (int i = 0; i < 5; i++)
		{
			assertEquals(Long.valueOf(3), fa.get("a" + i));
		}
		assertEquals(Long.valueOf(2), fb.get("b-2"));
		for (V1ClientSim.Order o : hub.orders)
		{
			assertEquals("every 1.x order once: " + o.uuids, o.filled, OtherVersionsTest.units(o.account.equals(nameA) ? fa : fb, o));
		}
		assertEquals(6, OtherVersionsTest.units(fa, onA));
		assertFalse("a frozen file saved without 2.0's trades isn't a deletion", OtherVersionsTest.held(w.rt));
		assertFalse("2.0's trades never reach the file", v1Offers(root.resolve(nameA + ".json")).contains("a0"));
		assertTrue("the one-time notice", w.rt.notices().stream()
			.anyMatch(n -> n.getAccountHash().equals(A) && n.getKind() == V2Runtime.Notice.Kind.ONE_X_SAVED));
		w.rt.dismissV1Notice(A).join();
		assertFalse(w.rt.notices().stream()
			.anyMatch(n -> n.getAccountHash().equals(A) && n.getKind() == V2Runtime.Notice.Kind.ONE_X_SAVED));

		// a restart: the same, nothing imported twice
		String v = view(w.rt);
		close(w);
		Client again = client();
		again.rt.checkV1Soon();
		settle();
		assertEquals(v, view(again.rt));
		assertFalse("dismissed for good", again.rt.notices().stream()
			.anyMatch(n -> n.getAccountHash().equals(A) && n.getKind() == V2Runtime.Notice.Kind.ONE_X_SAVED));
	}
}
