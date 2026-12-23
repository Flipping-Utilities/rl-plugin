package com.flippingutilities.v2.ingame;

import com.flippingutilities.model.Option;
import com.flippingutilities.utilities.InvalidOptionException;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.LiveTax;
import com.flippingutilities.v2.live.SaleResult;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.ui.OfferText;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.SlotState;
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
import java.util.stream.Collectors;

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
		ChipResolver.ChipSet set = ChipResolver.resolve(snap, W11Fixtures.context(false), W11Fixtures.options(),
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
		assertEquals("Profit +511,600 (1.7%) if sold, after tax | +511,600 (1.7%) if sold | +511K (1.7%) if sold | +511K if sold", outcome(snap, W11Fixtures.context(false)));
		assertEquals("Wiki buy 14.81M, sell 15.21M, margin +95.8K, 1.2K a day", text(set.getMarket()));
	}

	@Test
	public void buyChipsUseTheLimitAndCoins()
	{
		LiveSnapshot snap = W11Fixtures.snapshot();
		ChipResolver.ChipSet set = ChipResolver.resolve(snap, W11Fixtures.context(true), W11Fixtures.options(),
			ChipResolver.Settings.builder().build(), null);
		assertEquals(Long.valueOf(14_810_000L + 1), chip(set.getPrice(), Option.UNDERCUT).getValue());
		assertEquals(Long.valueOf(14_810_000L), chip(set.getPrice(), Option.WIKI_SELL).getValue());
		assertEquals(Long.valueOf(14_700_000L), chip(set.getPrice(), Option.LAST_BUY).getValue());
		assertEquals("8 limit, 3 bought", Long.valueOf(5), chip(set.getQuantity(), Option.REMAINING_LIMIT).getValue());
		assertEquals("80M / 14,810,001", Long.valueOf(5), chip(set.getQuantity(), Option.MAX_AFFORDABLE).getValue());
		assertEquals("est +478,995 (0.6%), after tax | est +478,995 (0.6%) | est +478K (0.6%) | est +478K", outcome(snap, W11Fixtures.context(true)));
		assertEquals("est +766,392 (0.6%), after tax, 3 over limit", outcome(snap, W11Fixtures.context(true).toBuilder().quantity(8).build()).split(" \\| ")[0]);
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

	private static String text(List<Seg> line)
	{
		return line.stream().map(Seg::getText).collect(Collectors.joining());
	}

	private static String outcome(LiveSnapshot snap, OfferContext ctx)
	{
		return ChipResolver.outcome(snap, ctx).stream().map(InGameTest::text).collect(Collectors.joining(" | "));
	}

	/** The offer screen and the slot it becomes say the same: a sale of more than was bought has no profit, and not a part of one. */
	@Test
	public void theOfferScreenGivesTheReasonInsteadOfAPartOfTheProfit()
	{
		LiveSnapshot snap = W11Fixtures.snapshot();
		OfferContext sell = W11Fixtures.context(false);
		assertEquals("1 missing buy", outcome(snap, sell.toBuilder().quantity(4).build()));
		assertEquals("missing buy", outcome(snap, sell.toBuilder().itemId(W11Fixtures.TBOW).quantity(1).build()));
		assertEquals("no wiki price", outcome(snap, W11Fixtures.context(true).toBuilder().itemId(2).geLimit(0).build()));
		assertEquals("no price yet", "", outcome(snap, sell.toBuilder().price(0).build()));
	}

	@Test
	public void anOldWikiPriceShowsItsAge()
	{
		LiveSnapshot snap = W11Fixtures.snapshot();
		OfferContext later = W11Fixtures.context(false).toBuilder().nowMs(NOW + 39 * 60_000).build();
		ChipResolver.ChipSet set = ChipResolver.resolve(snap, later, W11Fixtures.options(), ChipResolver.Settings.builder().build(), null);
		assertEquals("41m", chip(set.getPrice(), Option.UNDERCUT).getAge());
		assertEquals("41m", chip(set.getPrice(), Option.WIKI_BUY).getAge());
		assertNull("your own cost has no age", chip(set.getPrice(), Option.BREAK_EVEN).getAge());
		assertTrue(text(set.getMarket()), text(set.getMarket()).endsWith(", 41m old"));
	}

	@Test
	public void panelChipsHaveNoKeysAndMarkTheChosenOne()
	{
		ChipResolver.ChipSet set = ChipResolver.resolve(W11Fixtures.snapshot(), W11Fixtures.context(false),
			W11Fixtures.options(), ChipResolver.Settings.builder().build(), Option.UNDERCUT);
		List<Chip> panel = OfferStripModel.onPanel(set.getPrice(), 4, null);
		assertEquals(4, panel.size());
		assertTrue(panel.stream().allMatch(c -> c.getHotkey() == null && c.enabled()));
		assertEquals("the suggested one", Option.UNDERCUT, panel.stream().filter(Chip::isPreselected).findFirst().get().getProperty());
		Chip wiki = chip(set.getPrice(), Option.WIKI_BUY);
		LiveLoop.Pending chosen = new LiveLoop.Pending(W11Fixtures.AGS, wiki.getProperty(), wiki.getValue());
		assertEquals("a chosen one instead", Collections.singletonList(Option.WIKI_BUY), OfferStripModel.onPanel(set.getPrice(), 4, chosen)
			.stream().filter(Chip::isPreselected).map(Chip::getProperty).collect(Collectors.toList()));
	}

	@Test
	public void twoKeysOnOneSourceShowOneChip()
	{
		List<Option> options = new ArrayList<>(W11Fixtures.options());
		options.add(new Option("j", Option.WIKI_BUY, "+0", false));
		ChipResolver.ChipSet set = ChipResolver.resolve(W11Fixtures.snapshot(), W11Fixtures.context(false), options,
			ChipResolver.Settings.builder().build(), null);
		assertEquals(1, set.getPrice().stream().filter(c -> c.getProperty().equals(Option.WIKI_BUY)).count());
	}

	// ------------------------------------------------------------------ layout (cache geometry)

	static final Rectangle SETUP = new Rectangle(6, 40, 472, 258);
	static final Rectangle CONFIRM = new Rectangle(6 + 160, 40 + 209, 152, 40);
	static final Rectangle BACK = new Rectangle(17, 257, 30, 23);
	static final Rectangle TOTAL = new Rectangle(6, 40 + 172, 472, 20);

	@Test
	public void panelChipsFitTheFreeBandWithoutCoveringButtons()
	{
		StripLayout.Placement p = StripLayout.panel(SETUP, CONFIRM, Collections.singletonList(BACK), TOTAL);
		assertTrue("prices right of Confirm", p.getPrices().size() >= 4 && p.getPrices().stream().allMatch(r -> r.x >= CONFIRM.x + CONFIRM.width));
		assertTrue("quantities left of it", p.getQuantities().size() >= 2 && p.getQuantities().stream().allMatch(r -> r.x + r.width <= CONFIRM.x));
		List<Rectangle> all = new ArrayList<>(p.getPrices());
		all.addAll(p.getQuantities());
		all.add(p.getOutcome());
		for (Rectangle r : all)
		{
			assertTrue(r + " inside the panel", SETUP.contains(r));
			assertFalse(r + " over Confirm", r.intersects(CONFIRM));
			assertFalse(r + " over Back", r.intersects(BACK));
			assertFalse(r + " over the total", r.intersects(TOTAL));
		}
	}

	@Test
	public void panelChipsGiveWayWhenTheGameMoves()
	{
		Rectangle low = new Rectangle(TOTAL.x, TOTAL.y + 34, TOTAL.width, TOTAL.height);
		StripLayout.Placement p = StripLayout.panel(SETUP, CONFIRM, Collections.singletonList(BACK), low);
		p.getPrices().forEach(r -> assertFalse(r.intersects(low)));
		assertTrue(p.getPrices().size() < StripLayout.panel(SETUP, CONFIRM, Collections.singletonList(BACK), TOTAL).getPrices().size());
		assertNull("no room above Confirm", p.getOutcome());
		assertTrue(StripLayout.panel(SETUP, new Rectangle(), Collections.emptyList(), null).getPrices().isEmpty());
	}

	@Test
	public void chatboxChipsStayInsideTheChatbox()
	{
		Rectangle chat = new Rectangle(0, 0, 519, 130);
		int[] widths = new int[12];
		Arrays.fill(widths, 80);
		StripLayout.Placement p = StripLayout.chatbox(chat, widths);
		assertEquals("as many as fit on one row", 6, p.getPrices().size());
		p.getPrices().forEach(r -> assertTrue(chat.contains(r)));
		assertTrue(chat.contains(p.getOutcome()));
	}

	// ------------------------------------------------------------------ chat lines, HUD, slots, area

	@Test
	public void flipChatLines()
	{
		LiveSnapshot snap = W11Fixtures.snapshot();
		SaleResult rapier = snap.getSessionSales().stream().filter(s -> s.getItemId() == W11Fixtures.RAPIER).findFirst().get();
		assertEquals("[Flip] Sold 1 Ghrazi rapier, made +1,011,000 (ROI 4.0%)",
			FlipChatFormatter.flipText("Ghrazi rapier", rapier, null));

		SaleResult missing = new SaleResult("a", 1, "t", 0, 0, 0, 0, 0, 1, 1_476_000_000L, false, null, NOW, true);
		assertEquals("[Flip] Sold 1 Twisted bow for 1.47B, missing buy: fix it in the sidebar",
			FlipChatFormatter.flipText("Twisted bow", missing, null));
		assertEquals("[Flip] Sold 1 Twisted bow for 1.47B, missing buy (guess: from Kept +73M): fix it in the sidebar",
			FlipChatFormatter.flipText("Twisted bow", missing, "guess: from Kept +73M"));
		SaleResult noPrice = new SaleResult("a", 1, "t", 0, 0, 0, 0, 0, 1, 1_476_000_000L, true, null, NOW, true);
		assertEquals("a buy without a price is not a profit of 0, and nothing to fix", "[Flip] Sold 1 Twisted bow for 1.47B, cost unknown",
			FlipChatFormatter.flipText("Twisted bow", noPrice, null));

		SaleResult partial = new SaleResult("a", 1, "t", 2, 200, 300, 6, 94, 1, 150, false, NOW - 3_600_000L, NOW, true);
		assertEquals("[Flip] Sold 3 Item, made +94 (ROI 47.0%), 1 missing buy", FlipChatFormatter.flipText("Item", partial, null));

		assertEquals("Abyssal whip: undercut by 12.0K", FlipChatFormatter.stateText(snap.slot(3), NOW, W11Fixtures.IDLE));
		assertEquals("Twisted bow: idle 22m, not outbid", FlipChatFormatter.stateText(snap.slot(1), NOW, W11Fixtures.IDLE));
		assertEquals("Armadyl godsword: GE limit reset, 8 left to buy", FlipChatFormatter.limitResetText("Armadyl godsword", 8));
	}

	@Test
	public void hudCountsSlotStates()
	{
		Map<SlotView.State, Integer> c = HudRenderer.counts(W11Fixtures.snapshot(), NOW, W11Fixtures.IDLE);
		assertEquals(Integer.valueOf(2), c.get(SlotView.State.COMPETITIVE));
		assertEquals(Integer.valueOf(1), c.get(SlotView.State.OUTBID));
		assertEquals(Integer.valueOf(1), c.get(SlotView.State.IDLE));
		assertEquals(Integer.valueOf(2), c.get(SlotView.State.DONE));
	}

	private static SlotFace face(SlotView v, long now)
	{
		SlotRow row = SlotRow.of(v, now, W11Fixtures.IDLE);
		return SlotFace.of(row, OfferText.of(row, now), v.getRepricePrice() != null, now, true, true);
	}

	/** On the slot stands what the sidebar's row of the same offer says. */
	@Test
	public void aSlotSaysWhatTheSidebarSays()
	{
		LiveSnapshot snap = W11Fixtures.snapshot();
		for (SlotView v : snap.getSlots())
		{
			if (v.getPhase() == SlotView.Phase.EMPTY)
			{
				continue;
			}
			SlotRow row = SlotRow.of(v, NOW, W11Fixtures.IDLE);
			OfferText t = OfferText.of(row, NOW);
			SlotFace f = face(v, NOW);
			assertEquals(t.getGlyph(), f.getGlyph());
			assertEquals(row.getItemName(), row.getState() == SlotState.OUTBID ? "by 12.0K"
				: text(t.getFigure()) + (!row.isBuy() && row.getState() != SlotState.DONE ? " if sold" : ""), text(f.getFigure()));
			assertEquals(UiFormat.duration(NOW - v.getLastActivityAt()), f.getCorner().getText());
		}
		assertTrue(face(snap.slot(3), NOW).isReprice());
		assertEquals("made +1.01M", text(face(snap.slot(2), NOW).getFigure()));
		SlotView whip = snap.slot(3).toBuilder().marketPriceTime(NOW / 1000 - 41 * 60).build();
		assertEquals("no exact distance from an old price", "wiki 41m old", text(face(whip, NOW).getFigure()));
		SlotView offline = snap.slot(0).toBuilder().lastActivityAt(null).build();
		assertEquals("filled while logged out: unknown, not now", "", face(offline, NOW).getCorner().getText());
	}

	private static List<String> tooltip(LiveSnapshot snap, int slot, boolean armed)
	{
		SlotView v = snap.slot(slot);
		SlotRow row = SlotRow.of(v, NOW, W11Fixtures.IDLE);
		return SlotTooltip.lines(row, OfferText.of(row, NOW), v, snap.limit(v.getItemId()), NOW, armed).stream().map(Seg::getText).collect(Collectors.toList());
	}

	@Test
	public void theTooltipSaysWhatTheSlotRestsOn()
	{
		LiveSnapshot snap = W11Fixtures.snapshot();
		assertEquals(Arrays.asList("Undercut by 12.0K", "Selling 5 at 1,742,000 gp, 2 filled, last fill 47m ago",
			"Wiki price now: 1,730,000 gp, from 5m ago", "+335K if it fills, after tax", "Re-price to 1,729,999 for +300K, then Modify offer"), tooltip(snap, 3, false));
		assertEquals("Now modify the offer: 1,729,999 goes in the price box", tooltip(snap, 3, true).get(4));
		assertEquals(Arrays.asList("Idle 22m, not outbid", "Buying 1 at 1,476,000,000 gp, 0 filled", "Wiki price now: 1,470,000,000 gp, from 2m ago",
			"Estimate -3.80M if it fills and resells at wiki 1.477B, after tax"), tooltip(snap, 1, false));
		assertTrue(tooltip(snap, 4, false).toString(), tooltip(snap, 4, false).contains("GE limit: 9,600 of 18,000 left, resets in 3h40"));
	}

	/** The rest at the new price: what the slot would say had it been offered there. */
	@Test
	public void theRepriceSaysWhatItMakes()
	{
		SlotView whip = W11Fixtures.snapshot().slot(3);
		long perItem = LiveTax.netUnit(whip.getItemId(), 1_742_000, NOW) - LiveTax.netUnit(whip.getItemId(), 1_729_999, NOW);
		assertEquals(Long.valueOf(whip.getProfitIfFilled() - 3 * perItem), SlotTooltip.repriced(whip, NOW));
		SlotView buy = whip.toBuilder().buy(true).listedPrice(100).repricePrice(104L).filledQty(2).totalQty(5).profitIfFilled(50L).build();
		assertEquals(Long.valueOf(50 - 3 * 4), SlotTooltip.repriced(buy, NOW));
		assertNull(SlotTooltip.repriced(buy.toBuilder().profitIfFilled(null).build(), NOW));
	}

	/** In a price box the outcome follows what is typed there, not the offer's own price. */
	@Test
	public void theOutcomeFollowsTheTypedPrice()
	{
		LiveSnapshot snap = W11Fixtures.snapshot();
		OfferContext sell = W11Fixtures.context(false);
		ChipCache cache = new ChipCache();
		assertEquals(ChipResolver.outcome(snap, sell.toBuilder().price(15_000_000).build()), cache.outcome(snap, sell, UiFormat.parseGp("15m"), null));
		assertEquals("nothing typed yet", ChipResolver.outcome(snap, sell), cache.outcome(snap, sell, UiFormat.parseGp(""), null));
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
