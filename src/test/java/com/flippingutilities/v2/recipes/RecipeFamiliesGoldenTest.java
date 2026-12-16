package com.flippingutilities.v2.recipes;

import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.model.PartialOffer;
import com.flippingutilities.model.RecipeFlip;
import com.flippingutilities.utilities.Recipe;
import com.flippingutilities.utilities.RecipeItem;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Golden tests per recipe family, on the compiled-in catalog: the exact recipes flippers use, and the issues they fix.
 */
public class RecipeFamiliesGoldenTest
{
	private static final RecipeCatalog C = RecipeCatalogTest.CATALOG;
	private static final RecipeChains CHAINS = new RecipeChains(C, Collections.emptyList());

	// items
	private static final int PRAYER_4 = 2434, PRAYER_3 = 139, PRAYER_2 = 141, PRAYER_1 = 143;
	private static final int RANARR_UNF = 99, RANARR = 257, SNAPE = 231, VIAL_OF_WATER = 227;
	private static final int TORVA_HELM_D = 26376, TORVA_BODY_D = 26378, TORVA_LEGS_D = 26380;
	private static final int TORVA_HELM = 26382, TORVA_BODY = 26384, TORVA_LEGS = 26386, COMPONENTS = 26394;
	private static final int BANDOS_CHEST = 11832, BANDOS_TASSETS = 11834, TORVA_SET = 31145;
	private static final int SPIRIT_SHIELD = 12829, HOLY_ELIXIR = 12833, BLESSED = 12831, ELYSIAN_SIGIL = 12819, ELYSIAN = 12817;
	private static final int COINS = 995, NATURE = 561, RUNE_PLATEBODY = 1127;
	private static final int GREEN_LEATHER = 1745, THREAD = 1734, GREEN_BODY = 1135;
	private static final int ANTIDOTE_PP_4 = 5952, ZULRAH_SCALES = 12934, ANTI_VENOM_4 = 12905;

	private static CatalogRecipe recipe(String id)
	{
		String n = norm(id);
		return C.resolve(n).orElseThrow(() -> new AssertionError("missing " + n));
	}

	/** "r:231.99>139" -> "r:99.231>139": catalog ids list item ids in numeric order. */
	static String norm(String id)
	{
		String[] sides = id.substring(2).split(">");
		return "r:" + sortIds(sides[0]) + ">" + sortIds(sides[1]);
	}

	private static String sortIds(String s)
	{
		return Arrays.stream(s.split("[.]")).mapToInt(Integer::parseInt).sorted().mapToObj(String::valueOf)
			.collect(Collectors.joining("."));
	}

	private static Map<Integer, Qty> side(List<RecipeComponent> cs)
	{
		return cs.stream().collect(Collectors.toMap(RecipeComponent::getItemId, RecipeComponent::getQty, Qty::plus));
	}

	private static Map<Integer, Qty> qs(Object... kv)
	{
		Map<Integer, Qty> m = new HashMap<>();
		for (int i = 0; i < kv.length; i += 2)
		{
			Object v = kv[i + 1];
			m.put((Integer) kv[i], v instanceof Qty ? (Qty) v : Qty.parse(String.valueOf(v)));
		}
		return m;
	}

	private static void assertRecipe(CatalogRecipe r, Map<Integer, Qty> in, Map<Integer, Qty> out)
	{
		assertEquals(r.getId() + " inputs", in, side(r.getInputs()));
		assertEquals(r.getId() + " outputs", out, side(r.getOutputs()));
	}

	private static Map<Integer, Long> amounts(long... kv)
	{
		Map<Integer, Long> m = new HashMap<>();
		for (int i = 0; i < kv.length; i += 2)
		{
			m.put((int) kv[i], kv[i + 1]);
		}
		return m;
	}

	// ---------------------------------------------------------------- decant

	@Test
	public void decantsCoverEveryDosePairWithLcmQuantities()
	{
		assertRecipe(recipe("r:" + PRAYER_4 + ">" + PRAYER_3), qs(PRAYER_4, 3), qs(PRAYER_3, 4));
		assertRecipe(recipe("r:" + PRAYER_3 + ">" + PRAYER_4), qs(PRAYER_3, 4), qs(PRAYER_4, 3));
		assertRecipe(recipe("r:" + PRAYER_2 + ">" + PRAYER_4), qs(PRAYER_2, 2), qs(PRAYER_4, 1));
		assertRecipe(recipe("r:" + PRAYER_1 + ">" + PRAYER_3), qs(PRAYER_1, 3), qs(PRAYER_3, 1));
		for (PotionDoses p : C.getPotions())
		{
			int n = p.getDoses().size();
			long decants = C.getRecipes().stream().filter(r -> "decant".equals(r.getFamily())
				&& p.getDoses().stream().anyMatch(d -> d.getId() == r.getInputs().get(0).getItemId())).count();
			assertEquals(p.getName(), (long) n * (n - 1), decants);
		}
	}

	// ---------------------------------------------------------------- potion (#43)

	@Test
	public void potionsCanBeMadeFromHerbsAndUnfinishedPotionsIntoFourDoses()
	{
		assertRecipe(recipe("r:" + SNAPE + "." + RANARR_UNF + ">" + PRAYER_3), qs(RANARR_UNF, 1, SNAPE, 1), qs(PRAYER_3, 1));
		assertRecipe(recipe("r:" + RANARR_UNF + "." + SNAPE + ">" + PRAYER_4), qs(RANARR_UNF, 4, SNAPE, 4), qs(PRAYER_4, 3));
		assertRecipe(recipe("r:" + VIAL_OF_WATER + "." + SNAPE + "." + RANARR + ">" + PRAYER_4),
			qs(RANARR, 4, VIAL_OF_WATER, 4, SNAPE, 4), qs(PRAYER_4, 3));
		// every potion whose (3) is made from an unfinished potion can reach (4)
		for (CatalogRecipe r : C.getRecipes())
		{
			if (!"potion".equals(r.getFamily()) || !r.getName().matches("Making .*\\(3\\)") || r.getInputs().size() != 2)
			{
				continue;
			}
			PotionDoses p = C.potionOf(r.getOutputs().get(0).getItemId()).orElse(null);
			boolean fromUnf = r.getInputs().stream().anyMatch(c -> C.producersOf(c.getItemId()).stream()
				.anyMatch(u -> u.getName().endsWith("(unf)")));
			if (p == null || !fromUnf || p.getDoses().stream().noneMatch(d -> d.getDose() == 4))
			{
				continue;
			}
			int four = p.getDoses().stream().filter(d -> d.getDose() == 4).findFirst().get().getId();
			assertTrue(p.getName() + "(4)", C.producersOf(four).stream().anyMatch(x -> x.getName().contains("(4) from the unfinished")));
		}
	}

	@Test
	public void sellingAFourDosePotionOffersTheChainRecipes()
	{
		List<String> names = C.producersOf(PRAYER_4).stream().map(CatalogRecipe::getName).collect(Collectors.toList());
		assertTrue(names.toString(), names.contains("Making Prayer potion(4) from the unfinished potion"));
		assertTrue(names.toString(), names.contains("Making Prayer potion(4) from the herb"));
		assertTrue(names.toString(), names.contains("Decanting Prayer potion(3) to (4)"));
	}

	// ---------------------------------------------------------------- Torva chain

	@Test
	public void torvaRepairsAndBandosComponents()
	{
		assertRecipe(recipe("r:" + TORVA_HELM_D + "." + COMPONENTS + ">" + TORVA_HELM), qs(TORVA_HELM_D, 1, COMPONENTS, 1), qs(TORVA_HELM, 1));
		assertRecipe(recipe("r:" + TORVA_BODY_D + "." + COMPONENTS + ">" + TORVA_BODY), qs(TORVA_BODY_D, 1, COMPONENTS, 2), qs(TORVA_BODY, 1));
		// osrs-datasets also had a 1-component platelegs repair; the wiki says 2
		assertRecipe(recipe("r:" + TORVA_LEGS_D + "." + COMPONENTS + ">" + TORVA_LEGS), qs(TORVA_LEGS_D, 1, COMPONENTS, 2), qs(TORVA_LEGS, 1));
		assertRecipe(recipe("r:" + BANDOS_CHEST + ">" + COMPONENTS), qs(BANDOS_CHEST, 1), qs(COMPONENTS, 3));
		assertRecipe(recipe("r:" + BANDOS_TASSETS + ">" + COMPONENTS), qs(BANDOS_TASSETS, 1), qs(COMPONENTS, 2));
	}

	@Test
	public void torvaChainFlattensToTheCuratedChainRecipes() throws Exception
	{
		String chest = "r:" + BANDOS_CHEST + ">" + COMPONENTS;
		String tassets = "r:" + BANDOS_TASSETS + ">" + COMPONENTS;
		Object[][] cases = {
			{"r:" + TORVA_HELM_D + "." + COMPONENTS + ">" + TORVA_HELM, chest, "r:" + BANDOS_CHEST + "." + TORVA_HELM_D + ">" + TORVA_HELM},
			{"r:" + TORVA_BODY_D + "." + COMPONENTS + ">" + TORVA_BODY, chest, "r:" + BANDOS_CHEST + "." + TORVA_BODY_D + ">" + TORVA_BODY},
			{"r:" + TORVA_LEGS_D + "." + COMPONENTS + ">" + TORVA_LEGS, chest, "r:" + BANDOS_CHEST + "." + TORVA_LEGS_D + ">" + TORVA_LEGS},
			{"r:" + TORVA_HELM_D + "." + COMPONENTS + ">" + TORVA_HELM, tassets, "r:" + BANDOS_TASSETS + "." + TORVA_HELM_D + ">" + TORVA_HELM},
			{"r:" + TORVA_BODY_D + "." + COMPONENTS + ">" + TORVA_BODY, tassets, "r:" + BANDOS_TASSETS + "." + TORVA_BODY_D + ">" + TORVA_BODY},
			{"r:" + TORVA_LEGS_D + "." + COMPONENTS + ">" + TORVA_LEGS, tassets, "r:" + BANDOS_TASSETS + "." + TORVA_LEGS_D + ">" + TORVA_LEGS},
		};
		for (Object[] c : cases)
		{
			CatalogRecipe flat = CHAINS.flatten(norm((String) c[0]), Collections.singletonMap(COMPONENTS, norm((String) c[1])), false);
			CatalogRecipe curated = recipe((String) c[2]);
			// same ratio: scale the flattened chain to the curated recipe's output quantity
			int out = curated.getOutputs().get(0).getItemId();
			Qty k = curated.outputQty(out).dividedBy(flat.outputQty(out));
			assertRecipe(flat.scaled(k), side(curated.getInputs()), side(curated.getOutputs()));
		}
	}

	@Test
	public void wholeRunsLeaveSurplusComponentsAsAByproduct() throws Exception
	{
		CatalogRecipe flat = CHAINS.flatten(norm("r:" + TORVA_HELM_D + "." + COMPONENTS + ">" + TORVA_HELM),
			Collections.singletonMap(COMPONENTS, "r:" + BANDOS_CHEST + ">" + COMPONENTS), true);
		assertRecipe(flat, qs(TORVA_HELM_D, 1, BANDOS_CHEST, 1), qs(TORVA_HELM, 1, COMPONENTS, 2));
		assertTrue(flat.getOutputs().stream().anyMatch(o -> o.getItemId() == COMPONENTS && o.isByproduct()));
		assertTrue(flat.getId().startsWith("chain:r:" + TORVA_HELM_D));
	}

	@Test
	public void chainCyclesAreRejected()
	{
		// Torva set from pieces, the platebody from breaking a set: the set is its own ingredient
		String makeSet = norm("r:" + TORVA_HELM + "." + TORVA_BODY + "." + TORVA_LEGS + ">" + TORVA_SET);
		String breakSet = norm("r:" + TORVA_SET + ">" + TORVA_HELM + "." + TORVA_BODY + "." + TORVA_LEGS);
		recipe(makeSet);
		recipe(breakSet);
		try
		{
			CHAINS.flatten(makeSet, Collections.singletonMap(TORVA_BODY, breakSet), false);
			fail("cycle accepted");
		}
		catch (RecipeChains.ChainException expected)
		{
			assertTrue(expected.getMessage(), expected.getMessage().contains("cycle"));
		}
		// ingredient walks terminate on cycles and stop at the requested depth
		assertTrue(CHAINS.ingredientsOf(TORVA_BODY, 1).contains(COMPONENTS));
		assertFalse(CHAINS.ingredientsOf(TORVA_SET, 1).contains(TORVA_BODY_D));
		assertTrue(CHAINS.ingredientsOf(TORVA_SET, 2).contains(TORVA_BODY_D));
		assertTrue(CHAINS.ingredientsOf(TORVA_SET, RecipeChains.MAX_DEPTH).contains(BANDOS_TASSETS));
		assertFalse(CHAINS.ingredientsOf(TORVA_SET, RecipeChains.MAX_DEPTH).contains(TORVA_SET));
	}

	// ---------------------------------------------------------------- sigil / spirit shield

	@Test
	public void sigilShieldsAndTheirChainFromASpiritShield() throws Exception
	{
		String elysian = norm("r:" + BLESSED + "." + ELYSIAN_SIGIL + ">" + ELYSIAN);
		assertRecipe(recipe(elysian), qs(BLESSED, 1, ELYSIAN_SIGIL, 1), qs(ELYSIAN, 1));
		assertRecipe(recipe("r:" + COINS + "." + BLESSED + "." + ELYSIAN_SIGIL + ">" + ELYSIAN),
			qs(BLESSED, 1, ELYSIAN_SIGIL, 1, COINS, 1500000), qs(ELYSIAN, 1));
		CatalogRecipe flat = CHAINS.flatten(elysian,
			Collections.singletonMap(BLESSED, norm("r:" + SPIRIT_SHIELD + "." + HOLY_ELIXIR + ">" + BLESSED)), false);
		CatalogRecipe curated = recipe("r:" + SPIRIT_SHIELD + "." + HOLY_ELIXIR + "." + ELYSIAN_SIGIL + ">" + ELYSIAN);
		assertRecipe(flat, side(curated.getInputs()), side(curated.getOutputs()));
		assertEquals("sigil", curated.getFamily());
	}

	// ---------------------------------------------------------------- alch with coins (#80)

	@Test
	public void alchingMakesCoinsThatCountAsProceeds()
	{
		CatalogRecipe alch = new CatalogRecipe(V1Recipes.newCustomId(), "High alch rune platebody", "custom",
			Arrays.asList(RecipeComponent.of(RUNE_PLATEBODY, 1), RecipeComponent.of(NATURE, 1)),
			Collections.singletonList(RecipeComponent.of(COINS, 39000)), false, null, null);
		assertTrue(alch.problems().toString(), alch.problems().isEmpty());
		Map<Integer, Long> used = amounts(RUNE_PLATEBODY, 10, NATURE, 10);
		assertTrue(RecipeConsumption.fits(alch, used));
		assertEquals(Qty.of(10), RecipeConsumption.batches(alch, used));
		assertEquals(-390_000, RecipeConsumption.netCoins(alch, used));

		// v1 recipe flip: coins made are revenue, not expense
		OfferEvent body = buy("b", RUNE_PLATEBODY, 10, 37_000);
		OfferEvent nats = buy("n", NATURE, 10, 100);
		Map<Integer, Map<String, PartialOffer>> picked = new HashMap<>();
		picked.put(RUNE_PLATEBODY, Collections.singletonMap("b", new PartialOffer(body, 10)));
		picked.put(NATURE, Collections.singletonMap("n", new PartialOffer(nats, 10)));
		Recipe v1 = V1Recipes.toV1(alch);
		RecipeFlip flip = new RecipeFlip(v1, picked, RecipeConsumption.netCoins(alch, used));
		assertEquals(371_000, flip.getExpense());
		assertEquals(390_000, flip.getRevenue());
		assertEquals(19_000, flip.getProfit());
	}

	private static OfferEvent buy(String uuid, int item, int qty, long price)
	{
		OfferEvent o = new OfferEvent();
		o.setUuid(uuid);
		o.setItemId(item);
		o.setBuy(true);
		o.setPrice(price);
		o.setCurrentQuantityInTrade(qty);
		o.setTime(Instant.EPOCH);
		o.setState(GrandExchangeOfferState.BOUGHT);
		return o;
	}

	// ---------------------------------------------------------------- fractional (#35, #78)

	@Test
	public void threadIsAFifthPerCraftedItem()
	{
		CatalogRecipe body = recipe("r:" + THREAD + "." + GREEN_LEATHER + ">" + GREEN_BODY);
		assertRecipe(body, qs(GREEN_LEATHER, 3, THREAD, "0.2"), qs(GREEN_BODY, 1));
		Recipe v1 = V1Recipes.toV1(body);
		assertEquals(Arrays.asList(new RecipeItem(GREEN_LEATHER, 15), new RecipeItem(THREAD, 1)), v1.getInputs());
		assertEquals(Collections.singletonList(new RecipeItem(GREEN_BODY, 5)), v1.getOutputs());
		// 27 bodies from 81 leather used 6 threads (5.4 rounded up): fits within rounding
		assertTrue(RecipeConsumption.fits(body, amounts(GREEN_LEATHER, 81, THREAD, 6, GREEN_BODY, 27)));
		assertFalse(RecipeConsumption.fits(body, amounts(GREEN_LEATHER, 81, THREAD, 27, GREEN_BODY, 27)));
		// the old one-thread-per-body key still resolves to this recipe
		assertEquals(body.getId(), C.byLegacyKey("1734:1,1745:3|1135:1").get().getId());
	}

	@Test
	public void fractionalYieldFromTheIssue()
	{
		// #78: Alchemist amulet (+7.5% doses) and goggles: 1 Antidote++(4) + 18 scales -> 1.075 Anti-venom(4)
		CatalogRecipe av = new CatalogRecipe(V1Recipes.newCustomId(), "Anti-venom with amulet", "custom",
			Arrays.asList(RecipeComponent.of(ANTIDOTE_PP_4, 1), RecipeComponent.of(ZULRAH_SCALES, 18)),
			Collections.singletonList(RecipeComponent.of(ANTI_VENOM_4, Qty.parse("1.075"))), false, null, null);
		assertTrue(av.isFractional());
		assertEquals(40, av.integerMultiplier());
		assertTrue(RecipeConsumption.fits(av, amounts(ANTIDOTE_PP_4, 1, ZULRAH_SCALES, 18, ANTI_VENOM_4, 1)));
		assertTrue(RecipeConsumption.fits(av, amounts(ANTIDOTE_PP_4, 100, ZULRAH_SCALES, 1800, ANTI_VENOM_4, 107)));
		assertFalse(RecipeConsumption.fits(av, amounts(ANTIDOTE_PP_4, 1, ZULRAH_SCALES, 18, ANTI_VENOM_4, 3)));
		Recipe v1 = V1Recipes.toV1(av);
		assertEquals(Collections.singletonList(new RecipeItem(ANTI_VENOM_4, 43)), v1.getOutputs());
	}

	// ---------------------------------------------------------------- flexible (#61), by-products (#70), #27

	@Test
	public void aetherRunesAllowAnyRatio()
	{
		CatalogRecipe aether = recipe("r:566.7936.30771>30843");
		assertTrue(aether.isFlexible());
		assertEquals("rune", aether.getFamily());
		// 1240 essence + soul runes, Raiments: 2000 catalysts and runes
		assertTrue(RecipeConsumption.fits(aether, amounts(7936, 1240, 566, 1240, 30771, 2000, 30843, 2000)));
		assertFalse(RecipeConsumption.fits(aether, amounts(7936, 1240, 566, 1240, 30843, 2000)));
	}

	@Test
	public void fishByproductsAreOptional()
	{
		CatalogRecipe cut = recipe("r:32325>32307.32360");
		RecipeComponent yellowFin = cut.getOutputs().stream().filter(c -> c.getItemId() == 32360).findFirst().get();
		assertTrue(yellowFin.isByproduct());
		assertTrue(RecipeConsumption.fits(cut, amounts(32325, 10, 32307, 10)));
		assertTrue(RecipeConsumption.fits(cut, amounts(32325, 10, 32307, 10, 32360, 7)));
		assertFalse(RecipeConsumption.fits(cut, amounts(32325, 10, 32360, 7)));
	}

	@Test
	public void thammaronsUncharged()
	{
		// #27: Thammaron's sceptre (u) + Skull of Vet'ion -> Accursed sceptre (au)
		assertNotNull(recipe("r:22552.27673>27676"));
	}
}
