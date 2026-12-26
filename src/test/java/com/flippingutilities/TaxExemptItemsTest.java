package com.flippingutilities;

import com.flippingutilities.utilities.Constants;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

/**
 * The items without Grand Exchange tax are the site's (prices.osrs.cloud, src/lib/flips/tax.ts), id by id: it calculates the tax of every
 * synced result again, and refuses one that differs. When this fails, the wiki's list says which side is right
 * (https://oldschool.runescape.wiki/w/Grand_Exchange_tax).
 */
public class TaxExemptItemsTest
{
	/** OSRS_TAX_EXEMPT there. */
	private static final List<Integer> ALWAYS = Arrays.asList(
		1755, 5325, 1785, 2347, 1733, 13190, 233, 5341, 8794, 5329, 5343, 1735, 952, 5331);
	/** OSRS_NEW_TAX_EXEMPT there. */
	private static final List<Integer> SINCE_MAY_2025 = Arrays.asList(
		8011, 365, 2309, 882, 806, 1891, 8010, 28824, 2140, 2142, 3008, 3010, 3012, 3014, 8009, 3853, 347,
		884, 807, 28790, 379, 8008, 355, 2327, 558, 351, 2552, 329, 315, 886, 808, 8013, 361, 8007);

	@Test
	public void theyAreTheSites()
	{
		same(ALWAYS, Constants.TAX_EXEMPT_ITEMS);
		same(SINCE_MAY_2025, Constants.NEW_TAX_EXEMPT_ITEMS);
	}

	private static void same(List<Integer> site, Set<Integer> plugin)
	{
		Set<Integer> onlyThere = new TreeSet<>(site), onlyHere = new TreeSet<>(plugin);
		onlyThere.removeAll(plugin);
		onlyHere.removeAll(site);
		assertEquals("only on the site, only here", "[] []", onlyThere + " " + onlyHere);
	}
}
