package com.flippingutilities.ui.statistics.recipes.customrecipes;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ItemSearchTest
{
	private static List<ItemSearch.Entry> index()
	{
		List<ItemSearch.Entry> l = new ArrayList<>();
		// #69: many items contain "amethyst" and sort before the crystal itself in RuneLite's search
		String[] names = {"Amethyst arrow", "Amethyst arrowtips", "Amethyst bolt tips", "Amethyst broad bolts",
			"Amethyst dart", "Amethyst dart tip", "Amethyst javelin", "Amethyst javelin heads", "Amethyst arrow(p)",
			"Amethyst arrow(p+)", "Amethyst arrow(p++)", "Amethyst dart(p)", "Dragon dart", "Uncut amethyst"};
		int id = 21000;
		for (String n : names)
		{
			l.add(new ItemSearch.Entry(id++, n, true, false));
		}
		l.add(new ItemSearch.Entry(21347, "Amethyst", true, false));
		l.add(new ItemSearch.Entry(21348, "Amethyst", true, true)); // noted
		l.add(new ItemSearch.Entry(4151, "Abyssal whip", true, false));
		l.add(new ItemSearch.Entry(995, "Coins", false, false));
		l.add(new ItemSearch.Entry(30000, "Amethyst quest key", false, false));
		return l;
	}

	private static List<String> names(List<ItemSearch.Entry> l)
	{
		return l.stream().map(ItemSearch.Entry::getName).collect(Collectors.toList());
	}

	@Test
	public void exactNameComesFirst()
	{
		List<ItemSearch.Entry> hits = ItemSearch.search(index(), "Amethyst", 50, false, false);
		assertEquals(21347, hits.get(0).getId());
		assertEquals("shortest prefix match next", "Amethyst dart", hits.get(1).getName());
		assertEquals("word matches come after prefixes", "Uncut amethyst", hits.get(hits.size() - 1).getName());
		assertEquals(14, hits.size());
	}

	@Test
	public void filtersAndLimits()
	{
		assertEquals(3, ItemSearch.search(index(), "amethyst", 3, false, false).size());
		assertTrue(names(ItemSearch.search(index(), "amethyst", 50, true, false)).contains("Amethyst quest key"));
		assertEquals(2, ItemSearch.search(index(), "amethyst", 50, false, true).stream().filter(e -> e.getName().equals("Amethyst")).count());
		// coins are untradeable but always offered
		assertEquals("Coins", ItemSearch.search(index(), "coins", 50, false, false).get(0).getName());
	}

	@Test
	public void findsByIdAndIgnoresCase()
	{
		assertEquals(4151, ItemSearch.search(index(), "4151", 50, false, false).get(0).getId());
		assertEquals(4151, ItemSearch.search(index(), "id:4151", 50, false, false).get(0).getId());
		assertEquals("Abyssal whip", ItemSearch.search(index(), "WHIP", 50, false, false).get(0).getName());
		assertTrue(ItemSearch.search(index(), "  ", 50, true, true).isEmpty());
	}
}
