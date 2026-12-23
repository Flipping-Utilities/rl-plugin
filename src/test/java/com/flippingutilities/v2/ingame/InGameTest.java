package com.flippingutilities.v2.ingame;

import com.flippingutilities.model.Option;
import com.flippingutilities.utilities.InvalidOptionException;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.LiveTax;
import com.flippingutilities.v2.live.SaleResult;
import com.flippingutilities.v2.live.SlotView;
import org.junit.Test;

import javax.swing.JPanel;
import java.awt.Rectangle;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class InGameTest
{
	static final long NOW = W11Fixtures.NOW;
	static final JPanel SOURCE = new JPanel();

	static KeyEvent key(int code, int modifiers, char c)
	{
		return new KeyEvent(SOURCE, KeyEvent.KEY_PRESSED, 0, modifiers, code, c);
	}

	// ------------------------------------------------------------------ hotkeys

	@Test
	public void hotkeyMatchesKeyCodeAndExactModifiers()
	{
		Hotkey o = Hotkey.fromLegacyKey("o");
		assertEquals(KeyEvent.VK_O, o.getKeyCode());
		assertEquals(0, o.getModifiers());
		assertTrue(o.matches(key(KeyEvent.VK_O, 0, 'o')));
		assertFalse("ctrl+o is another hotkey", o.matches(key(KeyEvent.VK_O, InputEvent.CTRL_DOWN_MASK, 'o')));
		assertFalse(o.matches(key(KeyEvent.VK_P, 0, 'p')));

		Hotkey ctrlO = Hotkey.of(key(KeyEvent.VK_O, InputEvent.CTRL_DOWN_MASK, 'o'));
		assertEquals("Ctrl+O", ctrlO.label());
		assertTrue(ctrlO.matches(key(KeyEvent.VK_O, InputEvent.CTRL_DOWN_MASK, 'o')));
		assertFalse(ctrlO.matches(key(KeyEvent.VK_O, 0, 'o')));
		assertEquals(Hotkey.fromLegacyKey("o"), Hotkey.of(key(KeyEvent.VK_O, 0, 'o')));
	}

	@Test
	public void loneModifiersAreNotHotkeys()
	{
		assertNull(Hotkey.of(key(KeyEvent.VK_SHIFT, InputEvent.SHIFT_DOWN_MASK, KeyEvent.CHAR_UNDEFINED)));
		assertNull(Hotkey.of(key(KeyEvent.VK_CONTROL, InputEvent.CTRL_DOWN_MASK, KeyEvent.CHAR_UNDEFINED)));
	}

	@Test
	public void legacyKeysRoundTrip()
	{
		for (String k : Arrays.asList("a", "o", "p", "1", "f1"))
		{
			Hotkey h = Hotkey.fromLegacyKey(k);
			if (h != null)
			{
				assertEquals(k, h.legacyKey());
			}
		}
		assertNull(Hotkey.fromLegacyKey(null));
		assertNull(Hotkey.fromLegacyKey(""));
	}

	// ------------------------------------------------------------------ option migration

	static Option opt(String key, String property, boolean qty)
	{
		Option o = new Option(key, property, "+0", qty);
		o.setKeyCode(0);
		return o;
	}

	@Test
	public void instaOptionsBecomeWikiOptionsWithANotice()
	{
		List<Option> options = new ArrayList<>(Arrays.asList(
			opt("p", Option.INSTA_BUY, false),
			opt("l", Option.INSTA_SELL, false),
			opt("o", Option.LAST_BUY, false),
			opt("p", Option.REMAINING_LIMIT, true)));
		OptionMigration.Result r = OptionMigration.migrate(options, false);
		assertTrue(r.changed);
		assertEquals(Option.WIKI_BUY, options.get(0).getProperty());
		assertEquals(Option.WIKI_SELL, options.get(1).getProperty());
		assertEquals(2, r.migratedInsta.size());
		assertEquals("keys still work, now by key code", KeyEvent.VK_P, options.get(0).getKeyCode());
		assertEquals(KeyEvent.VK_O, options.get(2).getKeyCode());
		String notice = OptionMigration.noticeFor(r.migratedInsta);
		assertTrue(notice, notice.contains("P, L"));
		assertNull(OptionMigration.noticeFor(Collections.emptyList()));

		OptionMigration.Result again = OptionMigration.migrate(options, false);
		assertFalse("idempotent", again.changed);
		assertTrue(again.migratedInsta.isEmpty());
	}

	@Test
	public void newSourcesAreAddedOnceWithoutStealingKeys()
	{
		List<Option> options = new ArrayList<>(Arrays.asList(
			opt("e", Option.LAST_SELL, false),
			opt("i", Option.WIKI_SELL, false),
			opt("h", Option.GE_LIMIT, true)));
		OptionMigration.migrate(options, false);
		OptionMigration.Result r = OptionMigration.migrate(options, true);
		assertEquals(5, r.added.size());
		Option undercut = find(options, Option.UNDERCUT, false);
		Option breakEven = find(options, Option.BREAK_EVEN, false);
		Option held = find(options, Option.HELD, true);
		assertNull("i is taken by wiki sell", undercut.hotkey());
		assertNull("e is taken by last sell", breakEven.hotkey());
		assertNull("h is taken by ge limit", held.hotkey());
		assertEquals(Hotkey.fromLegacyKey("t"), find(options, Option.COST_PLUS, false).hotkey());
		assertEquals(Hotkey.fromLegacyKey("a"), find(options, Option.MAX_AFFORDABLE, true).hotkey());
		assertEquals("user options untouched", Option.LAST_SELL, options.get(0).getProperty());

		int size = options.size();
		OptionMigration.migrate(options, true);
		assertEquals("a source that exists is never added twice", size, options.size());
	}

	@Test
	public void defaultKeysAvoidThePromptsSuffixLetters()
	{
		// the GE prompt reads k/m/b as thousand/million/billion
		for (Option o : OptionMigration.defaults())
		{
			assertFalse(o.toString(), Arrays.asList("k", "m", "b").contains(o.getKey()));
		}
		for (Option o : OptionMigration.additions())
		{
			assertFalse(o.toString(), Arrays.asList("k", "m", "b").contains(o.getKey()));
		}
	}

	static Option find(List<Option> options, String property, boolean qty)
	{
		return options.stream().filter(o -> o.isQuantityOption() == qty && property.equals(o.getProperty())).findFirst().orElse(null);
	}

	// ------------------------------------------------------------------ chips

	static Chip chip(List<Chip> chips, String property)
	{
		return chips.stream().filter(c -> property.equals(c.getProperty())).findFirst().orElse(null);
	}

	@Test
	public void sellChipsResolveFromTheSnapshot()
	{
		LiveSnapshot snap = W11Fixtures.snapshot();
		ChipResolver.ChipSet set = ChipResolver.resolve(snap, InGamePreview.context(false), W11Fixtures.options(),
			ChipResolver.Settings.builder().build(), Option.UNDERCUT);

		Chip undercut = chip(set.getPrice(), Option.UNDERCUT);
		assertEquals(Long.valueOf(15_210_000L - 1), undercut.getValue());
		assertTrue(undercut.isPreselected());
		assertEquals(Hotkey.fromLegacyKey("o"), undercut.getHotkey());

		assertEquals(Long.valueOf(15_210_000L), chip(set.getPrice(), Option.WIKI_BUY).getValue());

		// break-even of the 3 held (29.3M + 14.7M): the lowest price whose after-tax net covers the average cost
		long be = chip(set.getPrice(), Option.BREAK_EVEN).getValue();
		long avg = (44_000_000L + 2) / 3;
		assertTrue(LiveTax.netUnit(W11Fixtures.AGS, be, NOW) >= avg);
		assertTrue(LiveTax.netUnit(W11Fixtures.AGS, be - 1, NOW) < avg);

		Chip lastSell = chip(set.getPrice(), Option.LAST_SELL);
		assertNull("never sold", lastSell.getValue());
		assertNotNull("greyed with a reason", lastSell.getReason());

		assertEquals(Long.valueOf(3), chip(set.getQuantity(), Option.HELD).getValue());
		assertEquals("Sell 2 @ 15,209,999", set.getOutcome().getLead());
		assertEquals("+511,600", set.getOutcome().getAmount());
		assertTrue(set.getOutcome().text(), set.getOutcome().text().contains("after tax"));
		assertNotNull(set.getMarketLine());
	}

	@Test
	public void buyChipsUseTheLimitAndCoins()
	{
		LiveSnapshot snap = W11Fixtures.snapshot();
		ChipResolver.ChipSet set = ChipResolver.resolve(snap, InGamePreview.context(true), W11Fixtures.options(),
			ChipResolver.Settings.builder().build(), null);
		assertEquals(Long.valueOf(14_810_000L + 1), chip(set.getPrice(), Option.UNDERCUT).getValue());
		assertEquals(Long.valueOf(14_810_000L), chip(set.getPrice(), Option.WIKI_SELL).getValue());
		assertEquals(Long.valueOf(14_700_000L), chip(set.getPrice(), Option.LAST_BUY).getValue());
		assertEquals("8 limit, 3 bought", Long.valueOf(5), chip(set.getQuantity(), Option.REMAINING_LIMIT).getValue());
		assertEquals("80M / 14,810,001", Long.valueOf(5), chip(set.getQuantity(), Option.MAX_AFFORDABLE).getValue());
		assertTrue(set.getOutcome().getLead().startsWith("Buy 5 @ 14,810,001"));
	}

	@Test
	public void chipsWithoutDataExplainWhy()
	{
		LiveSnapshot snap = W11Fixtures.snapshot();
		OfferContext unknown = OfferContext.builder().itemId(2).itemName("Cannonball").buy(false).price(200).quantity(10)
			.coins(0).geLimit(0).nowMs(NOW).build();
		ChipResolver.ChipSet set = ChipResolver.resolve(snap, unknown, W11Fixtures.options(),
			ChipResolver.Settings.builder().build(), null);
		for (Chip c : set.getPrice())
		{
			assertNull(c.getLabel(), c.getValue());
			assertNotNull(c.getLabel(), c.getReason());
		}
		try
		{
			ChipResolver.value(snap, unknown, ChipResolver.Settings.builder().build(), Option.BREAK_EVEN, "+0", false);
		}
		catch (InvalidOptionException e)
		{
			assertFalse(e.getMessage().isEmpty());
			return;
		}
		throw new AssertionError("expected a reason");
	}

	@Test
	public void modifiersApplyLikeOneX() throws InvalidOptionException
	{
		assertEquals(99, ChipResolver.applyModifier("-1", 100));
		assertEquals(90, ChipResolver.applyModifier("*0.9", 100));
		assertEquals(100, ChipResolver.applyModifier("+0", 100));
		assertEquals(150, ChipResolver.applyModifier("*1.5", 100));
	}

	@Test
	public void panelChipsHaveNoKeyBadges()
	{
		ChipResolver.ChipSet set = ChipResolver.resolve(W11Fixtures.snapshot(), InGamePreview.context(false),
			W11Fixtures.options(), ChipResolver.Settings.builder().build(), null);
		List<Chip> panel = OfferStripModel.panelChips(set);
		assertEquals(6, panel.size());
		assertTrue(panel.stream().allMatch(c -> c.getHotkey() == null));
		assertTrue(panel.get(5).isQuantity());
	}

	@Test
	public void twoKeysOnOneSourceShowOneChip()
	{
		List<Option> options = new ArrayList<>(W11Fixtures.options());
		options.add(new Option("j", Option.WIKI_BUY, "+0", false));
		ChipResolver.ChipSet set = ChipResolver.resolve(W11Fixtures.snapshot(), InGamePreview.context(false), options,
			ChipResolver.Settings.builder().build(), null);
		assertEquals(1, set.getPrice().stream().filter(c -> c.getProperty().equals(Option.WIKI_BUY)).count());
	}

	// ------------------------------------------------------------------ layout (cache geometry)

	static final Rectangle SETUP = new Rectangle(6, 40, 472, 258);
	static final Rectangle CONFIRM = new Rectangle(6 + 160, 40 + 209, 152, 40);
	static final Rectangle BACK = new Rectangle(17, 257, 30, 23);
	static final Rectangle TOTAL = new Rectangle(6 + 30, 40 + 171, 412, 19);

	@Test
	public void panelChipsFitTheFreeBandWithoutCoveringButtons()
	{
		int[] widths = {70, 70, 70, 70, 70, 70, 70};
		StripLayout.Placement p = StripLayout.panel(SETUP, CONFIRM, Collections.singletonList(BACK), TOTAL, 90, widths);
		assertEquals("2x2 right of Confirm, 1x2 left of it", 6, p.getChips().size());
		for (Rectangle r : p.getChips())
		{
			assertTrue(r + " inside the panel", SETUP.contains(r));
			assertFalse(r + " over Confirm", r.intersects(CONFIRM));
			assertFalse(r + " over Back", r.intersects(BACK));
			assertFalse(r + " over the total", r.intersects(TOTAL));
			assertTrue(r.width >= StripLayout.MIN_CHIP_WIDTH);
		}
		assertNotNull("outcome beside the total", p.getOutcome());
		assertTrue(p.getOutcome().x > TOTAL.x + TOTAL.width / 2 + 45);
	}

	@Test
	public void panelPlacementGivesUpWithoutWidgets()
	{
		assertTrue(StripLayout.panel(null, CONFIRM, Collections.emptyList(), null, 0, new int[]{70}).isEmpty());
		// Jagex moves the total bar down: fewer rows, never overlap
		Rectangle low = new Rectangle(TOTAL.x, TOTAL.y + 20, TOTAL.width, TOTAL.height);
		StripLayout.Placement p = StripLayout.panel(SETUP, CONFIRM, Collections.singletonList(BACK), low, 90, new int[]{70, 70, 70, 70, 70, 70});
		assertEquals(3, p.getChips().size());
		p.getChips().forEach(r -> assertFalse(r.intersects(low)));
	}

	@Test
	public void chatboxChipsStayInsideTheChatbox()
	{
		Rectangle chat = new Rectangle(0, 0, 519, 130);
		int[] widths = new int[12];
		Arrays.fill(widths, 80);
		StripLayout.Placement p = StripLayout.chatbox(chat, widths);
		assertEquals("as many as fit on one row", 6, p.getChips().size());
		p.getChips().forEach(r -> assertTrue(chat.contains(r)));
		assertTrue(chat.contains(p.getOutcome()));
	}

	// ------------------------------------------------------------------ chat lines, HUD, tooltip, area

	@Test
	public void flipChatLines()
	{
		LiveSnapshot snap = W11Fixtures.snapshot();
		SaleResult rapier = snap.getSessionSales().stream().filter(s -> s.getItemId() == W11Fixtures.RAPIER).findFirst().get();
		assertEquals("[Flip] Ghrazi rapier ×1 +1,011,000 (9h03, ROI 4.0%) · session " + com.flippingutilities.v2.live.LiveFormat.signedGp(snap.getSession().getProfit()),
			FlipChatFormatter.flipText("Ghrazi rapier", rapier, snap.getSession().getProfit()));

		SaleResult missing = new SaleResult("a", 1, "t", 0, 0, 0, 0, 0, 1, 1_476_000_000L, null, NOW, true);
		assertEquals("[Flip] Twisted bow ×1 sold 1.47B · missing buy, fix it in the sidebar",
			FlipChatFormatter.flipText("Twisted bow", missing, 0));

		SaleResult partial = new SaleResult("a", 1, "t", 2, 200, 300, 6, 94, 1, 150, NOW - 3_600_000L, NOW, true);
		assertTrue(FlipChatFormatter.flipText("Item", partial, 94).contains("· 1 missing buy"));

		assertEquals("[Flip] Abyssal whip idle 47m · wiki sell 1.73M, you list 1.74M",
			FlipChatFormatter.idleText(snap.slot(3), NOW));
		assertEquals("[Flip] GE limit reset: Armadyl godsword (8 available)",
			FlipChatFormatter.limitResetText("Armadyl godsword", 8));
	}

	@Test
	public void hudCountsSlotStates()
	{
		Map<SlotView.State, Integer> c = HudRenderer.counts(W11Fixtures.snapshot(), NOW, InGamePreview.IDLE);
		assertEquals(Integer.valueOf(2), c.get(SlotView.State.COMPETITIVE));
		assertEquals(Integer.valueOf(1), c.get(SlotView.State.OUTBID));
		assertEquals(Integer.valueOf(1), c.get(SlotView.State.IDLE));
		assertEquals(Integer.valueOf(2), c.get(SlotView.State.DONE));
	}

	@Test
	public void tooltipHasThreePlainLines()
	{
		LiveSnapshot snap = W11Fixtures.snapshot();
		List<SlotTooltipText.Line> outbid = SlotTooltipText.lines(snap.slot(3), null, NOW, InGamePreview.IDLE, false);
		assertEquals(4, outbid.size());
		assertEquals("Abyssal whip · undercut", outbid.get(0).getText());
		SlotView bow = snap.slot(1).toBuilder().competition(SlotView.Competition.OUTBID).marketPrice(1_477_200_000L).outbidBy(1_200_000).build();
		assertEquals("Twisted bow · outbid", SlotTooltipText.lines(bow, null, NOW, InGamePreview.IDLE, false).get(0).getText());
		assertEquals("Abyssal whip was undercut: wiki sell 1.73M, you list 1.74M", FlipChatFormatter.beatenText(snap.slot(3)));
		assertTrue(FlipChatFormatter.beatenText(bow), FlipChatFormatter.beatenText(bow).startsWith("Twisted bow was outbid: wiki buy "));
		assertTrue(outbid.get(1).getText(), outbid.get(1).getText().startsWith("Wiki sell is 1.73M, 12.0K below you"));

		List<SlotTooltipText.Line> idle = SlotTooltipText.lines(snap.slot(1), null, NOW, InGamePreview.IDLE, false);
		// the same compact price (1.47B) gets one more digit, not 10 digits that wrap the line
		assertTrue(idle.get(1).getText(), idle.get(1).getText().startsWith("Wiki buy 1.470B (2m ago), you bid 1.476B"));
		assertTrue(idle.get(2).getText(), idle.get(2).getText().contains("est -3.80M"));
	}

	@Test
	public void geAreaIsTheGrandExchangeOnly()
	{
		assertTrue(GeArea.contains(3164, 3487, 0));
		assertFalse("upstairs", GeArea.contains(3164, 3487, 1));
		assertFalse("Varrock square", GeArea.contains(3212, 3428, 0));
		assertFalse("Edgeville", GeArea.contains(3094, 3491, 0));
		assertEquals(GeArea.REGION_ID, GeArea.regionOf(3164, 3487));
	}
}
