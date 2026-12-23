package com.flippingutilities.itemview;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import net.runelite.http.api.item.ItemPrice;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * What players type and the item that has to come first, over a slice of the real catalog (id, name, gp traded a day). The
 * same cases as the search on prices.osrs.cloud. Add one here when somebody can't find an item.
 */
public class ItemMatchTest
{
	private static final String[][] CASES = {
		// exact names, also inside other names
		{"pyre logs", "Pyre logs"},
		{"dragon bones", "Dragon bones"},
		{"logs", "Logs"},
		{"bones", "Bones"},
		{"shark", "Shark"},
		{"coal", "Coal"},
		{"nature rune", "Nature rune"},
		{"Abyssal whip", "Abyssal whip"},
		{"dragon dagger", "Dragon dagger"},
		{"zulrah's scales", "Zulrah's scales"},
		{"old school bond", "Old school bond"},
		// part of a name
		{"whip", "Abyssal whip"},
		{"shadow", "Tumeken's shadow (uncharged)"},
		{"fang", "Osmumten's fang"},
		{"scythe", "Scythe of Vitur (uncharged)"},
		{"rapier", "Ghrazi rapier"},
		{"blowpipe", "Toxic blowpipe (empty)"},
		{"nightmare", "Nightmare staff"},
		{"avernic def", "Avernic defender hilt"},
		{"occult", "Occult necklace"},
		{"bandos chest", "Bandos chestplate"},
		{"dragon sci", "Dragon scimitar"},
		{"rune plate", "Rune platebody"},
		{"masori body", "Masori body"},
		{"scales", "Zulrah's scales"},
		{"prayer pot", "Prayer potion(4)"},
		{"chestplate bandos", "Bandos chestplate"},
		{"magic long", "Magic longbow"},
		{"cannonball", "Steel cannonball"},
		{"bond", "Old school bond"},
		{"blood", "Blood rune"},
		{"dharok helm", "Dharok's helm"},
		{"kodai", "Kodai wand"},
		{"ring of wealth", "Ring of wealth"},
		{"onyx bolts e", "Onyx bolts (e)"},
		// without the punctuation
		{"ahrims hood", "Ahrim's hood"},
		{"zulrahs scales", "Zulrah's scales"},
		{"black dhide body", "Black d'hide body"},
		{"prayer potion 4", "Prayer potion(4)"},
		{"dragonbones", "Dragon bones"},
		{"osmumtens fang", "Osmumten's fang"},
		{"sara brew 4", "Saradomin brew(4)"},
		// short names players use
		{"dscim", "Dragon scimitar"},
		{"bcp", "Bandos chestplate"},
		{"tbow", "Twisted bow"},
		{"acb", "Armadyl crossbow"},
		{"zcb", "Zaryte crossbow"},
		{"dcb", "Dragon crossbow"},
		{"rcb", "Rune crossbow"},
		{"dhcb", "Dragon hunter crossbow"},
		{"dhl", "Dragon hunter lance"},
		{"dwh", "Dragon warhammer"},
		{"ags", "Armadyl godsword"},
		{"bgs", "Bandos godsword"},
		{"sgs", "Saradomin godsword"},
		{"zgs", "Zamorak godsword"},
		{"dfs", "Dragonfire shield"},
		{"dbow", "Dark bow"},
		{"msb", "Magic shortbow"},
		{"dclaws", "Dragon claws"},
		{"claws", "Dragon claws"},
		{"d claws", "Dragon claws"},
		{"d boots", "Dragon boots"},
		{"d pick", "Dragon pickaxe"},
		{"bp", "Toxic blowpipe (empty)"},
		{"tassets", "Bandos tassets"},
		{"ely", "Elysian spirit shield"},
		{"prims", "Primordial boots"},
		{"pegs", "Pegasian boots"},
		{"tent whip", "Kraken tentacle"},
		{"sang", "Sanguinesti staff (uncharged)"},
		{"serp helm", "Serpentine helm (uncharged)"},
		{"ppot", "Prayer potion(4)"},
		{"sara brew", "Saradomin brew(4)"},
		{"super restore", "Super restore(4)"},
		{"nats", "Nature rune"},
		{"laws", "Law rune"},
		{"bofa", "Bow of Faerdhinen (inactive)"},
		{"gmaul", "Granite maul"},
		{"glory 4", "Amulet of glory(4)"},
		{"cballs", "Steel cannonball"},
		{"addy bar", "Adamantite bar"},
		{"mith ore", "Mithril ore"},
		{"zammy gs", "Zamorak godsword"},
		{"amy dart", "Amethyst dart"},
		{"rune scim", "Rune scimitar"},
		// typos
		{"pyer logs", "Pyre logs"},
		{"abysal whip", "Abyssal whip"},
		{"abbysal wip", "Abyssal whip"},
		{"twistd bow", "Twisted bow"},
		{"dragon scimmy", "Dragon scimitar"},
		{"dragon scimatar", "Dragon scimitar"},
		{"bandos chesplate", "Bandos chestplate"},
		{"armadyl crosbow", "Armadyl crossbow"},
		{"saradomin bew", "Saradomin brew(4)"},
		{"prayr potion", "Prayer potion(4)"},
		{"mithril platebdy", "Mithril platebody"},
		{"elysian spirit shied", "Elysian spirit shield"},
		{"ranar weed", "Ranarr weed"},
		{"natrue rune", "Nature rune"},
		{"amulet of furry", "Amulet of fury"},
		{"snapdragn", "Snapdragon"},
		{"toadflaks", "Toadflax"},
		{"dragon bnoes", "Dragon bones"},
		{"primordail boots", "Primordial boots"},
		{"osmuntens fang", "Osmumten's fang"},
		// item ids
		{"4151", "Abyssal whip"},
		{"2", "Steel cannonball"},
		{"20997", "Twisted bow"},
		{"536", "Dragon bones"},
	};

	private static final Map<Integer, Double> TRADED = new HashMap<>();
	private static final List<ItemPrice> ITEMS = items();

	private static List<ItemPrice> items()
	{
		List<ItemPrice> out = new ArrayList<>();
		try (Reader in = new InputStreamReader(ItemMatchTest.class.getResourceAsStream("/itemview/search-catalog.json"), StandardCharsets.UTF_8))
		{
			for (JsonElement e : new Gson().fromJson(in, JsonArray.class))
			{
				JsonArray row = e.getAsJsonArray();
				ItemPrice p = new ItemPrice();
				p.setId(row.get(0).getAsInt());
				p.setName(row.get(1).getAsString());
				TRADED.put(p.getId(), row.get(2).getAsDouble());
				out.add(p);
			}
		}
		catch (java.io.IOException e)
		{
			throw new AssertionError(e);
		}
		return out;
	}

	/** For the renders. */
	public static ItemCatalog catalog()
	{
		return new RuneLiteItemCatalog(() -> ITEMS, null, TRADED::get);
	}

	private static List<String> search(String query, boolean prices)
	{
		return new RuneLiteItemCatalog(() -> ITEMS, null, id -> prices ? TRADED.get(id) : 0).search(query, 10).stream().map(ItemRef::getName)
			.collect(Collectors.toList());
	}

	@Test
	public void whatPlayersTypeFindsTheItemTheyMean()
	{
		List<String> wrong = new ArrayList<>();
		for (String[] c : CASES)
		{
			List<String> found = search(c[0], true);
			if (found.isEmpty() || !found.get(0).equals(c[1]))
			{
				wrong.add(c[0] + ": " + c[1] + ", not " + found);
			}
		}
		assertEquals(String.join("\n", wrong), 0, wrong.size());
	}

	/** The real one, not a minigame's copy; but both while nobody knows which is traded. */
	@Test
	public void oneItemOfAName()
	{
		assertEquals(1, search("whip", true).stream().filter("Abyssal whip"::equals).count());
		assertEquals("[4151]", new RuneLiteItemCatalog(() -> ITEMS, null, TRADED::get).search("abyssal whip", 9).stream()
			.map(ItemRef::getId).collect(Collectors.toList()).toString());
	}

	/** A plural is no worse than the name: but what is called that comes first. */
	@Test
	public void plurals()
	{
		assertEquals("Shark", search("sharks", true).get(0));
		assertEquals("Dragon bones", search("dragon bones", true).get(0));
		assertEquals("Abyssal whip", search("whips", true).get(0));
	}

	/** Before the first prices come every item is as busy as the next. */
	@Test
	public void namesAndShortNamesWorkWithoutPrices()
	{
		for (String[] c : Arrays.asList(new String[]{"pyre logs", "Pyre logs"}, new String[]{"whip", "Abyssal whip"},
			new String[]{"tbow", "Twisted bow"}, new String[]{"4151", "Abyssal whip"}, new String[]{"nature rune", "Nature rune"}))
		{
			assertEquals(c[0], c[1], search(c[0], false).get(0));
		}
	}

	@Test
	public void oneLetterFindsItemsAndNonsenseFindsNone()
	{
		assertEquals(10, search("t", true).size());
		assertTrue(search("t", true).toString(), search("t", true).contains("Twisted bow"));
		assertEquals(new ArrayList<>(), search("zzzzqx", true));
		assertEquals(new ArrayList<>(), search("  '", true));
	}
}
