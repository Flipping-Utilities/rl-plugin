package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationPolicy;
import com.flippingutilities.v2.migration.MigrationPreview;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.migration.OldStock;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.ui.components.ChipBar;
import com.flippingutilities.v2.ui.components.Disclosure;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.RadioCard;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import java.awt.BorderLayout;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.Timer;

/**
 * How an account's 1.x past counts: the 1.x figures next to 2.0's, and the three ways to count it, on one page. Opened from
 * "Compare with 1.x" and the Data screen; an upgrade itself never waits for it. Nothing changes until Apply, and the 1.x
 * file is only read. Also every account's upgrade: loading, waiting for a login, done, or why it failed.
 * <p>
 * Runs on the EDT; the model only returns published state and queues work (never blocks).
 */
public final class MigrationWizard extends JPanel
{
	/** What the window reads and does (the runtime). */
	public interface Model
	{
		/** Upgrade state per v1 file (a copy). */
		Map<String, MigrationStatus> statuses();

		void apply(String file, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carryIn);

		/** With the answer for items bought over a year ago never sold (recalculate only). */
		default void apply(String file, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carryIn, OldStock.Answer oldStock)
		{
			apply(file, mode, carryIn);
		}

		void retry(String file);

		/** Everything stays as it is, and the player saw it. */
		default void keep(String file)
		{
		}

		/** The window closed without a choice. */
		default void closed(String file)
		{
		}

		long version();
	}

	static final int CARRY_PAGE = 20;
	static final String FIXED = "osrs.cloud has this account's history, and keeps the past counted as it was at the upgrade.";
	/** The way osrs.cloud has it can have replaced this PC's, with what the player had said of the old stock. */
	static final String GONE = "What you bought and never sold is in Holdings. Take out what you don't have any more with \"Gone…\" there.";

	private final Model model;
	private final IntFunction<String> names;
	private final Stack body = new Stack(6, Theme.BG);
	/** The two answers, pinned to the window's bottom edge. */
	private final JPanel bottom = new JPanel(new BorderLayout());
	private final Timer poll;
	private long seen = -1;
	private String file;
	private MigrationMode mode;
	private final Map<Integer, Pool> ticked = new LinkedHashMap<>();
	/** What was ticked before: without a change there is nothing to apply. */
	private Map<Integer, Pool> before = new LinkedHashMap<>();
	/** "Why?" under a "Used up" that isn't offered (folded: one quiet line until asked). */
	private Disclosure usedUpWhy;
	/** The answer for items bought over a year ago never sold (recalculate; {@link OldStock}): decide later by default. */
	private OldStock.Answer oldStock = OldStock.Answer.LATER;
	/** Carry-in rows shown (newest first); a big history has over a thousand, too many to lay out in one frame. */
	private int shown = CARRY_PAGE;

	public MigrationWizard(Model model, IntFunction<String> names)
	{
		super(new BorderLayout());
		this.model = model;
		this.names = names;
		setBackground(Theme.BG);
		body.border(javax.swing.BorderFactory.createEmptyBorder(8, 8, 8, 8));
		JScrollPane scroll = Ui.scroll(body);
		add(scroll, BorderLayout.CENTER);
		bottom.setBackground(Theme.BG);
		bottom.setBorder(javax.swing.BorderFactory.createCompoundBorder(
			javax.swing.BorderFactory.createMatteBorder(1, 0, 0, 0, Theme.RULE), javax.swing.BorderFactory.createEmptyBorder(4, 8, 8, 8)));
		add(bottom, BorderLayout.SOUTH);
		poll = new Timer(500, e -> refresh(false));
		addHierarchyListener(e ->
		{
			if ((e.getChangeFlags() & java.awt.event.HierarchyEvent.SHOWING_CHANGED) != 0)
			{
				shownOrHidden();
			}
		});
	}

	/** A hidden dialog keeps its contents: it polls only while it shows, and says when it closed. */
	private void shownOrHidden()
	{
		if (isShowing() == poll.isRunning())
		{
			return;
		}
		if (isShowing())
		{
			poll.start();
			refresh(true);
			return;
		}
		poll.stop();
		if (file != null)
		{
			model.closed(file);
		}
	}

	/** Opens on a file (the account in view), or the first that needs the user. */
	public void open(String preferredFile)
	{
		file = preferredFile;
		mode = null;
		ticked.clear();
		oldStock = OldStock.Answer.LATER;
		shown = CARRY_PAGE;
		refresh(true);
	}

	public void refresh(boolean force)
	{
		long v = model.version();
		if (!force && v == seen)
		{
			return;
		}
		seen = v;
		Map<String, MigrationStatus> all = model.statuses();
		if (file == null || !all.containsKey(file))
		{
			file = all.values().stream().filter(MigrationWizard::choosing).map(MigrationStatus::getV1File)
				.findFirst().orElse(all.isEmpty() ? null : all.keySet().iterator().next());
		}
		body.removeAll();
		bottom.removeAll();
		bottom.setVisible(false);
		MigrationStatus s = file == null ? null : all.get(file);
		if (s == null)
		{
			body.add(WrapText.small("There is no 1.x history here.", Theme.MUTED));
		}
		else if (choosing(s))
		{
			choices(s);
		}
		else
		{
			state(s);
		}
		if (all.size() > 1)
		{
			body.add(Ui.spacer(6));
			body.add(new SectionHeader("Accounts"));
			for (MigrationStatus o : all.values())
			{
				FlatButton b = FlatButton.link(label(o), () -> open(o.getV1File())).alignLeft();
				body.add(b);
			}
		}
		body.revalidate();
		body.repaint();
		bottom.revalidate();
		bottom.repaint();
	}

	/** The setup window's choice is open: a file's numbers, or an upgraded account's review. */
	static boolean choosing(MigrationStatus s)
	{
		return s != null && s.getPreview() != null
			&& (s.getState() == MigrationStatus.State.WIZARD || s.getState() == MigrationStatus.State.REVIEW);
	}

	/** Puts the step's buttons in the pinned bottom bar. */
	private void footer(FlatButton back, FlatButton primary)
	{
		JPanel row = new JPanel(new java.awt.GridLayout(1, 2, 8, 0));
		row.setOpaque(false);
		row.add(back);
		if (primary != null)
		{
			row.add(primary);
		}
		bottom.add(row, BorderLayout.CENTER);
		bottom.setVisible(true);
	}

	static String label(MigrationStatus s)
	{
		String name = s.getDisplayName() == null ? s.getV1File() : s.getDisplayName();
		switch (s.getState())
		{
			case QUEUED:
			case RUNNING:
				return name + UiFormat.DOT + "loading";
			case WAITING:
				return name + UiFormat.DOT + "loads when it logs in";
			case WIZARD:
			case REVIEW:
			case MIGRATED:
			case CONFIRMED:
				return name;
			case FAILED:
			default:
				return name + UiFormat.DOT + "didn't load";
		}
	}

	// ------------------------------------------------------------------ states

	private void state(MigrationStatus s)
	{
		String name = s.getDisplayName();
		switch (s.getState())
		{
			case QUEUED:
			case RUNNING:
			{
				Stack card = Ui.card(Theme.CARD, Theme.RULE, 6, 6);
				card.add(new Txt(Theme.bold(), Theme.TEXT).text(s.isOpen() ? "Counting" : "Loading"));
				card.add(new ProgressLine(s.getProgress() < 0 ? -1 : s.getProgress()));
				card.add(WrapText.small(s.getTotal() > 0 ? UiFormat.qty(s.getDone()) + " of " + UiFormat.qty(s.getTotal()) + " offers" : "Reading the 1.x file", Theme.LIGHT));
				card.add(WrapText.small("Keep playing: new offers are recorded too.", Theme.MUTED));
				body.add(card);
				break;
			}
			case WAITING:
			{
				Stack card = Ui.card(Theme.INFO_BG, Theme.INFO_EDGE, 6, 6);
				card.add(new Txt(Theme.bold(), Theme.TEXT).text(name));
				MigrationStatus.Found f = s.getFound();
				card.add(WrapText.small("Its 1.x history is safe" + (f == null ? "" : ": " + UiFormat.plural(f.getOffers(), "offer", "offers")) + ". Log in to load it.", Theme.TEXT));
				body.add(card);
				break;
			}
			case MIGRATED:
			case CONFIRMED:
			{
				Stack card = Ui.card(Theme.POS_BG, Theme.POS_EDGE, 6, 6);
				card.add(new Txt(Theme.bold(), Theme.TEXT).text(name));
				MigrationStatus.Both all = s.getBoth() != null ? s.getBoth() : new MigrationStatus.Both(s.getV1AllTime(), s.getV2AllTime());
				card.add(row("All time", UiFormat.signedGp(all.getV2AllTime()), Theme.profit(all.getV2AllTime())));
				card.add(row("1.x showed", UiFormat.signedGp(all.getV1AllTime()), Theme.LIGHT));
				if (s.getMode() != null)
				{
					card.add(WrapText.small(title(s.getMode()) + ". " + text(s.getMode()), Theme.LIGHT));
				}
				if (s.getBackupAt() > 0)
				{
					card.add(WrapText.small(FirstRunCards.fromBackup(name, UiFormat.date(s.getBackupAt(), java.time.ZoneId.systemDefault())), Theme.WARN));
				}
				body.add(card);
				FlatButton close = FlatButton.primary("Close", this::close);
				footer(close, null);
				break;
			}
			case FAILED:
			default:
			{
				Stack card = Ui.card(Theme.BANNER_BG, Theme.BANNER_EDGE, 6, 6);
				card.add(new Txt(Theme.bold(), Theme.WARN).text(name + "'s 1.x file didn't load"));
				card.add(WrapText.small("The file is still there, unchanged." + (s.isOpen() ? " New trades are recorded meanwhile." : ""), Theme.TEXT));
				if (s.getError() != null)
				{
					card.add(WrapText.small(s.getError(), Theme.MUTED));
				}
				card.add(Ui.buttons(FlatButton.link("Try again", () -> model.retry(s.getV1File())),
					FlatButton.link("Copy details", () -> Toolkit.getDefaultToolkit().getSystemClipboard()
						.setContents(new StringSelection(s.getDetails() == null ? String.valueOf(s.getError()) : s.getDetails()), null))));
				body.add(card);
			}
		}
	}

	// ------------------------------------------------------------------ how the past counts

	private void choices(MigrationStatus s)
	{
		MigrationPreview p = s.getPreview();
		MigrationMode now = s.getMode();
		if (mode == null)
		{
			mode = now != null ? now : MigrationPolicy.defaultMode(p.getOrders(), p);
			before = new LinkedHashMap<>(p.getHeld());
			ticked.clear();
			ticked.putAll(before);
		}
		if (oldStock == OldStock.Answer.USED && p.getOldStock() != null && p.getOldStock().usedUpOutOfScale(p.getV2AllTime()))
		{
			oldStock = OldStock.Answer.LATER; // not offered for this account
		}
		body.add(new Txt(Theme.bold(), Theme.TEXT).text("How " + (s.getDisplayName() == null ? "the" : s.getDisplayName() + "'s") + " past counts"));
		boolean fixed = s.isOnSite() && now != null;
		if (fixed)
		{
			mode = now;
			body.add(WrapText.small(FIXED, Theme.LIGHT));
			Stack card = Ui.card(Theme.CARD, Theme.RULE, 4, 6);
			card.add(Txt.regular(title(now), Theme.TEXT));
			card.add(WrapText.small(text(now), Theme.MUTED));
			body.add(card);
			if (now == MigrationMode.RECALC)
			{
				body.add(WrapText.small(GONE, Theme.LIGHT));
			}
		}
		else
		{
			body.add(WrapText.small("Nothing changes until you press Apply" + (s.isGoesUp() ? ". You can change it until osrs.cloud has this account."
				: ", and you can change it again later.") + " Your 1.x file and your trades since the upgrade stay as they are.", Theme.LIGHT));
			for (MigrationMode m : MigrationMode.values())
			{
				long total = m == MigrationMode.RECALC ? recalculatedTotal(p) : m == MigrationMode.HYBRID ? p.getV1AllTime() : 0;
				body.add(choice(m, total, m == now));
			}
		}
		if (mode != MigrationMode.FRESH)
		{
			nextTo(p);
		}
		boolean asks = mode != MigrationMode.RECALC && !p.getUnsold().isEmpty();
		if (asks)
		{
			stillOwned(p.getUnsold());
		}
		if (fixed && !asks && (now != MigrationMode.RECALC || p.getOldStock() == null))
		{
			footer(FlatButton.primary("Close", () ->
			{
				model.keep(file);
				close();
			}), null);
			return;
		}
		boolean same = mode == now && ticked.equals(before) && oldStock == OldStock.Answer.LATER;
		footer(FlatButton.ghost("Leave it as it is", () ->
		{
			model.keep(file);
			close();
		}), FlatButton.primary("Apply", this::apply).disabled(same ? "This is how it counts now" : null));
	}

	/** With the answer for what was bought long ago: a loss shows in the total before Apply. */
	private long recalculatedTotal(MigrationPreview p)
	{
		return p.getPeriods().stream().filter(r -> "All time".equals(r.getLabel())).mapToLong(r -> p.v2With(r, oldStock)).findFirst().orElse(p.getV2AllTime());
	}

	private void close()
	{
		java.awt.Window w = javax.swing.SwingUtilities.getWindowAncestor(this);
		if (w != null)
		{
			w.setVisible(false);
		}
	}

	private static String title(MigrationMode m)
	{
		return m == MigrationMode.RECALC ? "The 2.0 way" : m == MigrationMode.HYBRID ? "As 1.x showed it" : "Start at zero";
	}

	private static String text(MigrationMode m)
	{
		return m == MigrationMode.RECALC ? "Each sale is matched once, with the buys before it. 1.x matched them anew for every period."
			: m == MigrationMode.HYBRID ? "Totals from before the upgrade stay the same. Sales after it are matched with the buys before them."
			: "Profit counts from the upgrade on. Old trades stay in each item's history.";
	}

	private static JComponent row(String label, String value, java.awt.Color color)
	{
		return Ui.row(Txt.small(label, Theme.LABEL), null, Txt.regular(value, color), 6);
	}

	private JComponent choice(MigrationMode m, long total, boolean now)
	{
		Stack c = new Stack(1, Theme.CARD);
		Txt t = new Txt(Theme.regular(), Theme.TEXT);
		t.segs(Seg.of(title(m), Theme.TEXT), Seg.of(now ? "   now" : "", Theme.INFO, Theme.small()));
		c.add(Ui.row(t, null, Txt.regular(UiFormat.signedGp(total), Theme.profit(total)), 6));
		c.add(WrapText.small(text(m), Theme.MUTED));
		RadioCard card = new RadioCard(c, () -> mode == m, () -> choose(m));
		card.setBackground(Theme.CARD);
		return card;
	}

	private static String ago(long ms)
	{
		long days = ms / 86_400_000L;
		return days < 2 ? "lately" : days < 730 ? days + " days ago" : days / 365 + " years ago";
	}

	/** The figures of 1.x and of counting again, and the one question that can ask. */
	private void nextTo(MigrationPreview p)
	{
		body.add(new SectionHeader("1.x next to 2.0"));
		body.add(previewTable(p, mode == MigrationMode.RECALC ? oldStock : OldStock.Answer.LATER));
		if (p.getMissingBuyQty() > 0)
		{
			body.add(WrapText.small(UiFormat.plural(p.getMissingBuyItems(), "item was", "items were") + " sold without a buy on record. Those sales"
				+ " count once you say what the items cost (Profit, To review).", Theme.LIGHT));
		}
		if (p.getLateTrades() > 0)
		{
			body.add(WrapText.small(UiFormat.plural(p.getLateTrades(), "trade", "trades") + " came days late, and older sales aren't matched with"
				+ (p.getLateTrades() == 1 ? " it" : " them") + ". \"Late trades: recalculate?\" in Profit, To review does that, on every PC.", Theme.LIGHT));
		}
		if (!p.getBiggest().isEmpty())
		{
			body.add(new SectionHeader("Biggest differences"));
			for (MigrationPreview.ItemChange c : p.getBiggest())
			{
				// old -> new in neutral colours; only the signed change is coloured (a smaller total isn't "good")
				long delta = c.getV2() - c.getV1();
				Txt t = Txt.small("", Theme.TEXT).right();
				t.segs(Seg.of(UiFormat.gp(c.getV1()) + " -> " + UiFormat.gp(c.getV2()) + "  ", Theme.LIGHT), Seg.of(UiFormat.signedGp(delta), Theme.profit(delta)));
				body.add(Ui.row(Txt.small(name(c.getItemId()), Theme.TEXT), null, t, 6));
			}
			if (p.getMoreItems() > 0)
			{
				body.add(Txt.small(UiFormat.plural(p.getMoreItems(), "more item changes", "more items change") + " by less", Theme.MUTED));
			}
		}
		if (p.getOldStock() != null && mode == MigrationMode.RECALC)
		{
			body.add(oldStockRow(p.getOldStock(), p.getV2AllTime()));
		}
	}

	/** What 1.x thinks was never sold: a past that isn't counted again doesn't know what is left of it. */
	private void stillOwned(List<MigrationPreview.Unsold> all)
	{
		// what was ticked before comes first: it can be far down a long list, and is what may have to change
		List<MigrationPreview.Unsold> unsold = new ArrayList<>(all);
		unsold.sort(java.util.Comparator.comparing(u -> !before.containsKey(u.getItemId())));
		body.add(new SectionHeader("Which of these do you still have?"));
		body.add(WrapText.small("Tick them to keep them in stock. The others wait in Profit, To review. You can change this here at any time.", Theme.MUTED));
		for (MigrationPreview.Unsold u : unsold.subList(0, Math.min(shown, unsold.size())))
		{
			boolean on = ticked.containsKey(u.getItemId());
			JCheckBox box = Ui.check(new JCheckBox());
			box.setSelected(on);
			box.setToolTipText(on ? "Untick: it waits in To review" : "Tick if you still have it");
			box.addActionListener(e ->
			{
				if (box.isSelected())
				{
					ticked.put(u.getItemId(), Pool.FLIP);
				}
				else
				{
					ticked.remove(u.getItemId());
				}
				refresh(true);
			});
			Stack text = new Stack(0, Theme.CARD);
			text.add(Txt.regular(name(u.getItemId()), Theme.TEXT));
			text.add(Txt.small(UiFormat.exact(u.getQty()) + " bought for " + UiFormat.gp(u.getCost()) + ", " + ago(System.currentTimeMillis() - u.getNewestAt()), Theme.MUTED));
			JPanel row = Ui.row(box, text, null, 4);
			row.setBackground(Theme.CARD);
			row.setOpaque(true);
			body.add(row);
			if (!on)
			{
				continue;
			}
			// the sidebar's words for the three kinds of holdings (Holdings, Move to, item page)
			ChipBar<Pool> pools = new ChipBar<Pool>().add(Pool.FLIP, MoveTarget.FLIP.label).add(Pool.MERCH, MoveTarget.INVEST.label)
				.add(Pool.PERSONAL, MoveTarget.KEPT.label);
			pools.setSelected(ticked.get(u.getItemId()));
			pools.onSelect(v ->
			{
				ticked.put(u.getItemId(), v);
				refresh(true); // (Apply)
			});
			body.add(Ui.row(Txt.small("Put in", Theme.MUTED), pools, null, 4));
		}
		if (unsold.size() > shown)
		{
			int left = unsold.size() - shown;
			body.add(FlatButton.link("Show " + Math.min(CARRY_PAGE, left) + " more (" + UiFormat.qty(left) + " older left)", () ->
			{
				shown += CARRY_PAGE;
				refresh(true);
			}).alignLeft());
		}
		long cost = unsold.stream().filter(u -> ticked.containsKey(u.getItemId())).mapToLong(MigrationPreview.Unsold::getCost).sum();
		if (!ticked.isEmpty())
		{
			body.add(Ui.row(Txt.small("In stock", Theme.LABEL), null, Txt.small(UiFormat.plural(ticked.size(), "item", "items") + ", " + UiFormat.gp(cost), Theme.TEXT), 4));
		}
	}

	/** One answer for the whole group of items bought over a year ago never sold (W4: answers at upgrade time). */
	private JComponent oldStockRow(OldStock.Summary o, long allTime)
	{
		Stack c = Ui.card(Theme.CARD, Theme.RULE, 4, 6);
		// the facts first, on their own line; one short instruction under them
		c.add(Txt.small("Bought over a year ago, never sold: what happened?", Theme.LABEL));
		c.add(new Txt(Theme.regular(), Theme.TEXT).text(UiFormat.qty(o.getItems()) + " items" + UiFormat.DOT + "cost " + UiFormat.gp(o.getCost())));
		boolean usedUp = !o.usedUpOutOfScale(allTime);
		c.add(oldStockChoice(OldStock.Answer.KEEP, "I still have them", "They stay in Flip stock."));
		c.add(oldStockChoice(OldStock.Answer.CLOSE, "Sold or used elsewhere",
			"No change to your profit."));
		if (usedUp)
		{
			c.add(oldStockChoice(OldStock.Answer.USED, "Used up",
				"Counted as a loss of " + UiFormat.gp(o.getCost()) + " at each item's last trade."));
		}
		else
		{
			// a disabled radio, not removed or turned into bare text: the list keeps its rhythm; one quiet line, the
			// reason one click away
			Stack off = new Stack(1);
			off.add(Txt.small("Used up (not offered)", Theme.FAINT.brighter()));
			usedUpWhy = new Disclosure("Why?", WrapText.small(OldStock.outOfScaleReason(o.getCost(), allTime, "they"), Theme.DIM));
			off.add(usedUpWhy);
			RadioCard disabled = new RadioCard(off, () -> false, () -> { });
			disabled.setBackground(Theme.CARD);
			disabled.setEnabled(false);
			c.add(disabled);
		}
		c.add(oldStockChoice(OldStock.Answer.LATER, "Decide later", "They wait in Profit, To review."));
		if (o.getPartsItems() > 0)
		{
			c.add(WrapText.small("Not in it: " + UiFormat.qty(o.getPartsQty()) + " recipe parts (" + UiFormat.qty(o.getPartsItems())
				+ (o.getPartsItems() == 1 ? " item" : " items") + ", cost " + UiFormat.gp(o.getPartsCost())
				+ "). To review matches them to their sales.", Theme.MUTED));
		}
		return c;
	}

	/** One old-stock answer as a radio row with its consequence, the same pattern as the decision screen. */
	private JComponent oldStockChoice(OldStock.Answer a, String title, String consequence)
	{
		Stack t = new Stack(1);
		t.add(Txt.small(title, Theme.TEXT));
		t.add(WrapText.small(consequence, Theme.LIGHT));
		RadioCard card = new RadioCard(t, () -> oldStock == a, () ->
		{
			oldStock = a;
			refresh(true);
		});
		card.setBackground(Theme.CARD);
		return card;
	}

	private JComponent previewTable(MigrationPreview p, OldStock.Answer old)
	{
		Stack t = Ui.card(Theme.CARD, Theme.RULE, 4, 6);
		boolean again = mode == MigrationMode.RECALC;
		t.add(cells(Txt.small("", Theme.MUTED), Txt.small("1.x", again ? Theme.MUTED : Theme.TEXT), Txt.small("2.0", again ? Theme.TEXT : Theme.MUTED),
			Txt.small("Difference", Theme.MUTED)));
		for (MigrationPreview.Row r : p.getPeriods())
		{
			boolean count = "Flips".equals(r.getLabel());
			long after = p.v2With(r, old);
			long by = after - r.getV1();
			t.add(cells(Txt.small(r.getLabel(), Theme.LABEL), figure(r.getV1(), count, !again), figure(after, count, again),
				Txt.small(count ? (by > 0 ? "+" : "") + UiFormat.exact(by) : UiFormat.signedGp(by), count ? Theme.LIGHT : Theme.profit(by))));
		}
		return t;
	}

	/** The figures that count are bigger, and coloured as money. */
	private static Txt figure(long value, boolean count, boolean counts)
	{
		String text = count ? UiFormat.qty(value) : UiFormat.gp(value);
		return counts ? Txt.regular(text, count ? Theme.TEXT : Theme.profit(value)) : Txt.small(text, Theme.LIGHT);
	}

	private static JPanel cells(Txt first, Txt... rest)
	{
		JPanel row = new JPanel(new java.awt.GridLayout(1, 1 + rest.length, 6, 0));
		row.setOpaque(false);
		row.add(first);
		for (Txt t : rest)
		{
			row.add(t.right());
		}
		return row;
	}

	private String name(int itemId)
	{
		String n = names.apply(itemId);
		return n == null ? "Unknown item #" + itemId : n;
	}

	private void apply()
	{
		Map<Integer, MigrationBuild.CarryIn> carry = new HashMap<>();
		MigrationStatus s = model.statuses().get(file);
		if (s == null || s.getPreview() == null)
		{
			return;
		}
		if (mode != MigrationMode.RECALC)
		{
			for (MigrationPreview.Unsold u : s.getPreview().getUnsold())
			{
				Pool pool = ticked.get(u.getItemId());
				if (pool != before.get(u.getItemId())) // (only what was changed here: the rest can have been said on another PC since)
				{
					carry.put(u.getItemId(), pool == null ? MigrationBuild.CarryIn.NONE : new MigrationBuild.CarryIn(u.getQty(), pool));
				}
			}
		}
		model.apply(file, mode, carry, mode == MigrationMode.RECALC ? oldStock : OldStock.Answer.LATER);
		mode = null;
		ticked.clear();
		oldStock = OldStock.Answer.LATER;
		refresh(true);
	}

	/** Thin progress bar; a negative fraction shows a moving segment (no estimate yet). */
	private static final class ProgressLine extends JComponent
	{
		private final double fraction;

		ProgressLine(double fraction)
		{
			this.fraction = fraction;
			setPreferredSize(new java.awt.Dimension(100, 4));
		}

		@Override
		protected void paintComponent(java.awt.Graphics g)
		{
			g.setColor(Theme.RULE);
			g.fillRect(0, 0, getWidth(), getHeight());
			g.setColor(Theme.INFO);
			if (fraction < 0)
			{
				int w = getWidth() / 4;
				int x = (int) ((System.currentTimeMillis() / 8) % (getWidth() + w)) - w;
				g.fillRect(x, 0, w, getHeight());
			}
			else
			{
				g.fillRect(0, 0, (int) (getWidth() * Math.min(1, fraction)), getHeight());
			}
		}
	}

	/** Picks a mode, as a click on its card does. */
	void choose(MigrationMode m)
	{
		mode = m;
		refresh(true);
	}

	/** For tests: ticks (pool) or unticks (null) a carry-in row. */
	void tick(int itemId, Pool pool)
	{
		if (pool == null)
		{
			ticked.remove(itemId);
		}
		else
		{
			ticked.put(itemId, pool);
		}
		refresh(true);
	}

	/** For tests: the "Show more" link of the carry-in list. */
	void showMore()
	{
		shown += CARRY_PAGE;
		refresh(true);
	}

	/** For tests: a chip of the old-stock row. */
	void answerOldStock(OldStock.Answer a)
	{
		oldStock = a;
		refresh(true);
	}

	/** For tests: the Apply button. */
	void applyNow()
	{
		apply();
	}

	/** For tests: opens the "Why?" of a "Used up" that isn't offered. */
	void openUsedUpWhy()
	{
		if (usedUpWhy != null)
		{
			usedUpWhy.setOpen(true);
		}
	}

	/** For tests: the visible text, top to bottom. */
	List<String> texts()
	{
		List<String> out = new ArrayList<>();
		collect(body, out);
		collect(bottom, out);
		return out;
	}

	private static void collect(java.awt.Container c, List<String> out)
	{
		for (java.awt.Component k : c.getComponents())
		{
			if (!k.isVisible())
			{
				continue;
			}
			if (k instanceof Txt)
			{
				out.add(((Txt) k).plainText());
			}
			else if (k instanceof WrapText)
			{
				out.add(((WrapText) k).plainText());
			}
			else if (k instanceof FlatButton)
			{
				out.add("[" + ((FlatButton) k).getText() + "]");
			}
			else if (k instanceof SectionHeader)
			{
				out.add(((SectionHeader) k).text());
			}
			if (k instanceof java.awt.Container)
			{
				collect((java.awt.Container) k, out);
			}
		}
	}
}
