package com.flippingutilities.v2.data;

import com.flippingutilities.v2.data.GeHistoryDedup.Key;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public class GeHistoryDedupTest
{
	private static final Key WHIP = new Key(4151, true, 1, 1_500_000);
	private static final Key RUNES = new Key(561, false, 1000, 120);
	private static final Key RUNES_OTHER_PRICE = new Key(561, false, 1000, 121);

	@Test
	public void identicalEntriesAreAMultiset()
	{
		List<Key> tab = Arrays.asList(WHIP, WHIP, WHIP, RUNES);
		boolean[] tracked = GeHistoryDedup.tracked(tab, Arrays.asList(WHIP, WHIP));
		assertArrayEquals(new boolean[]{true, true, false, false}, tracked);
	}

	@Test
	public void priceSideAndQuantityMustAllMatch()
	{
		List<Key> tab = Arrays.asList(RUNES, new Key(561, true, 1000, 120), new Key(561, false, 999, 120));
		assertArrayEquals(new boolean[]{false, false, false}, GeHistoryDedup.tracked(tab, Collections.singletonList(RUNES_OTHER_PRICE)));
	}

	@Test
	public void importingWritesOnlyTheUntrackedCopiesWhicheverAreTicked()
	{
		List<Key> tab = Arrays.asList(WHIP, WHIP, WHIP);
		// one whip tracked; the user ticks the 2nd and 3rd copies (or all three): two are written
		assertEquals(Arrays.asList(1, 2), GeHistoryDedup.toImport(tab, Arrays.asList(1, 2), Collections.singletonList(WHIP)));
		assertEquals(Arrays.asList(0, 1), GeHistoryDedup.toImport(tab, Arrays.asList(0, 1, 2), Collections.singletonList(WHIP)));
	}

	@Test
	public void importingTwiceAddsNothingTheSecondTime()
	{
		List<Key> tab = Arrays.asList(WHIP, RUNES, RUNES);
		List<Key> store = new ArrayList<>();
		HashSet<Integer> all = new HashSet<>(Arrays.asList(0, 1, 2));
		for (int i : GeHistoryDedup.toImport(tab, all, store))
		{
			store.add(tab.get(i));
		}
		assertEquals(3, store.size());
		assertEquals(Collections.emptyList(), GeHistoryDedup.toImport(tab, all, store));
	}

	@Test
	public void outOfRangeSelectionsAreIgnored()
	{
		assertEquals(Collections.singletonList(0), GeHistoryDedup.toImport(Collections.singletonList(WHIP), Arrays.asList(0, 5, -1), Collections.emptyList()));
	}
}
