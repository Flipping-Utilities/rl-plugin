package com.flippingutilities.v2.ui.sample;

import com.flippingutilities.model.Option;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.GeImportSource;
import com.flippingutilities.v2.ui.model.OfferSetupSource;
import com.flippingutilities.v2.ui.model.RecipeEditorSource;
import com.flippingutilities.v2.ui.model.RecipeEditorSource.RecipeDraft;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/** In-memory sources for the ported screens (offer setup, custom recipes, GE history import): renders and tests. */
public final class SampleSurfaces
{
	private SampleSurfaces()
	{
	}

	public static OfferSetupSource offerSetup()
	{
		List<List<OfferSetupSource.OptionRow>> rows = new ArrayList<>();
		rows.add(Arrays.asList(
			new OfferSetupSource.OptionRow(false, Option.UNDERCUT, "-1", KeyEvent.VK_U, 0),
			new OfferSetupSource.OptionRow(false, Option.WIKI_BUY, "+0", KeyEvent.VK_B, 0),
			new OfferSetupSource.OptionRow(false, Option.WIKI_SELL, "*0.99", KeyEvent.VK_S, InputEvent.CTRL_DOWN_MASK),
			new OfferSetupSource.OptionRow(true, Option.GE_LIMIT, "+0", KeyEvent.VK_L, 0),
			new OfferSetupSource.OptionRow(true, Option.GE_LIMIT, "*0.5", 0, 0)));
		return new OfferSetupSource()
		{
			@Override
			public Snapshot options()
			{
				return new Snapshot(rows.get(rows.size() - 1));
			}

			@Override
			public ActionResult save(List<OptionRow> r)
			{
				rows.add(r);
				return ActionResult.done("Offer setup saved", () -> rows.remove(rows.size() - 1));
			}
		};
	}

	public static RecipeEditorSource recipes()
	{
		List<RecipeDraft> store = new ArrayList<>(Arrays.asList(
			new RecipeDraft("c:aether", "Aether runes", Arrays.asList(new RecipeDraft.Line(7936, "Pure essence", "1"),
				new RecipeDraft.Line(566, "Soul rune", "1"), new RecipeDraft.Line(564, "Cosmic rune", "1")),
				Collections.singletonList(new RecipeDraft.Line(30843, "Aether rune", "1")), false),
			new RecipeDraft("c:sunfire", "Sunfire splinters", Collections.singletonList(new RecipeDraft.Line(28924, "Sunfire splinters", "2/3")),
				Collections.singletonList(new RecipeDraft.Line(28929, "Sun-kissed bones", "1")), true)));
		return new RecipeEditorSource()
		{
			@Override
			public List<RecipeDraft> recipes()
			{
				return new ArrayList<>(store);
			}

			@Override
			public ActionResult save(RecipeDraft r)
			{
				store.add(new RecipeDraft("c:" + store.size(), r.getName(), r.getInputs(), r.getOutputs(), r.isFlexible()));
				return ActionResult.done("Added " + r.getName(), null);
			}

			@Override
			public ActionResult remove(String id)
			{
				store.removeIf(r -> r.getId().equals(id));
				return ActionResult.done("Removed", null);
			}
		};
	}

	public static GeImportSource geImport(String account)
	{
		boolean[] tracked = {true, true, false, false, true, false};
		return new GeImportSource()
		{
			@Override
			public Snapshot tab()
			{
				return new Snapshot("sample", account, Collections.unmodifiableList(Arrays.asList(
					new Row(0, 4151, "Abyssal whip", false, 1, 1_512_000, tracked[0]),
					new Row(1, 4151, "Abyssal whip", true, 1, 1_480_000, tracked[1]),
					new Row(2, 560, "Death rune", true, 12_000, 198, tracked[2]),
					new Row(3, 11802, "Armadyl godsword", true, 1, 14_650_000, tracked[3]),
					new Row(4, 565, "Blood rune", false, 5_000, 241, tracked[4]),
					new Row(5, 2434, "Prayer potion(4)", true, 500, 8_120, tracked[5]))), null);
			}

			@Override
			public ActionResult importRows(String tabId, Set<Integer> indexes)
			{
				indexes.forEach(i -> tracked[i] = true);
				return ActionResult.done("Added " + indexes.size() + " trades from the GE history", null);
			}
		};
	}
}
