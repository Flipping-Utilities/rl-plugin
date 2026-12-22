package com.flippingutilities.v2.ui.offer;

import com.flippingutilities.model.Option;
import com.flippingutilities.v2.ingame.Hotkey;
import com.flippingutilities.v2.settings.ProfileOfferSetup;
import com.flippingutilities.v2.settings.ProfileOptions;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.OfferSetupSource.OptionRow;
import com.google.gson.Gson;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.Test;

import static org.junit.Assert.*;

/** The offer setup screen's edits (pure, over immutable rows) and its source over the profile options. */
public class OfferSetupModelTest
{
	private static final List<OptionRow> ROWS = Arrays.asList(
		new OptionRow(false, Option.UNDERCUT, "+0", KeyEvent.VK_U, 0),
		new OptionRow(false, Option.WIKI_BUY, "-5", 0, 0),
		new OptionRow(true, Option.GE_LIMIT, "+0", KeyEvent.VK_U, 0));

	@Test
	public void aHotkeyMovesWithinItsSideOnly()
	{
		List<OptionRow> out = OfferSetupModel.withHotkey(ROWS, 1, new Hotkey(KeyEvent.VK_U, 0));
		assertEquals("the price row that had U loses it", 0, out.get(0).getKeyCode());
		assertEquals(KeyEvent.VK_U, out.get(1).getKeyCode());
		assertEquals("the quantity side keeps its U", KeyEvent.VK_U, out.get(2).getKeyCode());
		assertEquals(-1, OfferSetupModel.clash(out, 1, false, KeyEvent.VK_U, 0));
		assertEquals(1, OfferSetupModel.clash(out, 0, false, KeyEvent.VK_U, 0));
		assertEquals("Ctrl+O", OfferSetupModel.hotkeyLabel(new OptionRow(false, Option.UNDERCUT, "+0", KeyEvent.VK_O,
			InputEvent.CTRL_DOWN_MASK)));
		assertEquals("No key", OfferSetupModel.hotkeyLabel(ROWS.get(1)));
		assertEquals(0, OfferSetupModel.withHotkey(ROWS, 0, null).get(0).getKeyCode());
	}

	@Test
	public void modifiersAreCheckedAndBadOnesLeaveTheRowsAlone()
	{
		assertNull(OfferSetupModel.modifierProblem("+2"));
		assertNull(OfferSetupModel.modifierProblem("*0.9"));
		assertNotNull(OfferSetupModel.modifierProblem("lots"));
		assertSame(ROWS, OfferSetupModel.withModifier(ROWS, 0, "lots"));
		assertEquals("-3", OfferSetupModel.withModifier(ROWS, 0, " -3 ").get(0).getModifier());
		assertEquals(Option.WIKI_SELL, OfferSetupModel.withProperty(ROWS, 1, Option.WIKI_SELL).get(1).getProperty());
		List<OptionRow> added = OfferSetupModel.add(ROWS, true);
		assertEquals(4, added.size());
		assertEquals(Option.GE_LIMIT, added.get(3).getProperty());
		assertEquals(ROWS.subList(1, 3), OfferSetupModel.remove(ROWS, 0));
	}

	@Test
	public void rowsRoundTripThroughOptions()
	{
		assertEquals(ROWS, OfferSetupModel.rows(OfferSetupModel.options(ROWS)));
	}

	@Test
	public void theProfileSourceSavesTheListAndUndoes() throws Exception
	{
		Path dir = Files.createTempDirectory("offer-setup-");
		try
		{
			ProfileOptions p = ProfileOptions.load(Filepath.Unchecked.getRooted(dir), new Gson(), null);
			ProfileOfferSetup source = new ProfileOfferSetup(() -> p);
			List<OptionRow> before = source.options().getRows();
			assertFalse("the defaults are there", before.isEmpty());

			ActionResult r = source.save(ROWS);
			assertTrue(r.isOk());
			assertEquals(ROWS, source.options().getRows());
			assertEquals(ROWS, OfferSetupModel.rows(ProfileOptions.load(Filepath.Unchecked.getRooted(dir), new Gson(), null).options()));
			r.getUndo().run();
			assertEquals(before, source.options().getRows());

			assertFalse(source.save(Arrays.asList(new OptionRow(false, Option.UNDERCUT, "lots", 0, 0))).isOk());
			assertEquals(before, source.options().getRows());
			assertNull("still loading", new ProfileOfferSetup(() -> null).options());
			assertFalse(new ProfileOfferSetup(() -> null).save(ROWS).isOk());
		}
		finally
		{
			try (Stream<Path> files = Files.walk(dir))
			{
				files.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(f -> f.toFile().delete());
			}
		}
	}
}
