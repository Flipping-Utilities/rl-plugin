package com.flippingutilities.v2.unresolved;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

import static com.flippingutilities.v2.unresolved.UnresolvedKit.A;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.B;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.D;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.H;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.T;
import static com.flippingutilities.v2.unresolved.UnresolvedPassCacheTest.BREW3;
import static com.flippingutilities.v2.unresolved.UnresolvedPassCacheTest.BREW4;
import static com.flippingutilities.v2.unresolved.UnresolvedPassCacheTest.TBOW;
import static com.flippingutilities.v2.unresolved.UnresolvedPassCacheTest.WHIP;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The pass cache keeps phase 1's rows under {@link Det#VERSION}: a detector change that doesn't bump it would show
 * the old rows from every cache file. This pins what phase 1 produces on a fixture covering each phase-1 detector, as a
 * hash per version. When it fails, the output changed: bump {@link Det#VERSION} and put the new hash under the new
 * version (keep the old lines: they document what each version produced).
 */
public class DetVersionTest
{
	/** Det.VERSION → hash of the fixture's phase-1 rows. */
	private static final Map<Integer, String> GOLDEN = new HashMap<>();

	static
	{
		GOLDEN.put(4, "4c5d93ab16ad22d0");
		// (a sale of which only some has its ingredients: not in the fixture)
		GOLDEN.put(5, "4c5d93ab16ad22d0");
		// (the same, with ingredients bought between its parts)
		GOLDEN.put(6, "4c5d93ab16ad22d0");
		// (sales from before the upgrade, where 1.x's results were kept, and items whose purchases were all deleted)
		GOLDEN.put(7, "4c5d93ab16ad22d0");
		// (the fixture has two records of one order, perhaps, since this one)
		GOLDEN.put(8, "3f3785eb20ecdb84");
		// (orders that were running in a 1.x file, which has no listed price: not in the fixture)
		GOLDEN.put(9, "3f3785eb20ecdb84");
	}

	/** One of each phase-1 row: recipe, decant, cross-account, missing buy (kept and rebought), broken order, a dismantle split by value. */
	static UnresolvedKit fixture()
	{
		UnresolvedKit k = UnresolvedPassCacheTest.profile();
		// broken order: a double import of one buy
		k.trade(A, TBOW, true, 1, 1_500_000_000L, T, true);
		k.trade(A, TBOW, true, 1, 1_500_000_000L, T, true);
		k.trade(A, TBOW, false, 1, 1_600_000_000L, T + D, true);
		// decant: 3-dose brews bought, 4-dose sold
		k.trade(A, BREW3, true, 8, 6_000L, T, true);
		k.trade(A, BREW4, false, 3, 9_000L, T + H, true);
		// reverse: a whip sold without a buy, bought back hours later (on B)
		k.trade(B, WHIP, true, 1, 1_600_000L, T - 400 * D, true);
		k.trade(B, WHIP, false, 1, 1_700_000L, T - 399 * D, true);
		k.trade(B, WHIP, false, 1, 1_800_000L, T, true);
		k.trade(B, WHIP, true, 1, 1_650_000L, T + 9 * H, true);
		// a dismantle: the toxic staff's fang sold, its cost split with the staff of the dead by value
		k.trade(B, 12902, true, 1, 10_000_000L, T, true);
		k.trade(B, 12932, false, 1, 6_000_000L, T + D, true);
		k.prices.put(12932, 6_000_000L);
		k.prices.put(11791, 3_000_000L);
		// one order that two PCs recorded, perhaps: the second found more than the first had seen
		k.order(A, WHIP, "pc1", 5, 1_500_000L, 10, new long[]{3, T, 1});
		k.order(A, WHIP, "pc2", 5, 1_500_000L, 10, new long[]{5, T + H, 0});
		return k;
	}

	static String phaseOneHash(UnresolvedService s) throws Exception
	{
		List<String> rows = new ArrayList<>();
		for (Suggestion x : s.view().getSuggestions())
		{
			// phase 2 (long held) isn't kept between passes
			if (!Det.STALE.equals(x.getDetector()))
			{
				rows.add(UnresolvedPassCacheTest.describe(x));
			}
		}
		Collections.sort(rows);
		MessageDigest md = MessageDigest.getInstance("SHA-256");
		StringBuilder hex = new StringBuilder();
		for (byte b : md.digest(String.join("\n", rows).getBytes(StandardCharsets.UTF_8)))
		{
			hex.append(String.format("%02x", b));
		}
		return hex.substring(0, 16);
	}

	@Test
	public void detectorOutputMatchesItsVersion() throws Exception
	{
		UnresolvedKit k = fixture();
		UnresolvedService s = UnresolvedPassCacheTest.service(k, null);
		List<String> detectors = new ArrayList<>();
		s.view().getSuggestions().forEach(x -> detectors.add(x.getDetector()));
		for (String d : new String[]{Det.RECIPE, Det.DECANT, Det.CROSS_ACCOUNT, Det.MISSING_BUY, Det.BROKEN})
		{
			assertTrue("the fixture has a " + d + " row: " + detectors, detectors.contains(d));
		}
		assertTrue("a rebuy guess", s.view().getSuggestions().stream().anyMatch(x -> Det.REVERSE.equals(x.getGuessChoice())));
		assertTrue("a dismantle guess", s.view().getSuggestions().stream().anyMatch(x -> x.getItemId() == 12932 && Det.RECIPE.equals(x.getDetector())));
		String hash = phaseOneHash(s);
		assertEquals("detector output changed: bump Det.VERSION and update this hash (Det.VERSION " + Det.VERSION + " -> " + hash + ")",
			GOLDEN.get(Det.VERSION), hash);
	}
}
