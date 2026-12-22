package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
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
import com.flippingutilities.v2.ui.components.Stepper;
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
 * The upgrade window (mockup 05): every v1 file's state, and for a large history the three steps (choose, preview,
 * carry-in), then progress, done and "Couldn't finish". Stats stay on 1.x until Apply; nothing is ticked by default
 * in the carry-in; the recalculation is recommended when the v1/v2 gap is large.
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

		long version();
	}

	private static final int STEP_CHOOSE = 1;
	private static final int STEP_PREVIEW = 2;
	private static final int STEP_CARRY = 3;
	static final int CARRY_PAGE = 20;

	private final Model model;
	private final IntFunction<String> names;
	private final Stack body = new Stack(6, Theme.BG);
	/** Back / primary, pinned to the window's bottom edge so they sit in the same place on every step. */
	private final JPanel bottom = new JPanel(new BorderLayout());
	private final Timer poll;
	private long seen = -1;
	private String file;
	private int step = STEP_CHOOSE;
	private MigrationMode mode;
	private final Map<Integer, Pool> ticked = new LinkedHashMap<>();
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
	}

	@Override
	public void addNotify()
	{
		super.addNotify();
		poll.start();
		refresh(true);
	}

	@Override
	public void removeNotify()
	{
		poll.stop();
		super.removeNotify();
	}

	/** Opens on a file (the account in view), or the first that needs the user. */
	public void open(String preferredFile)
	{
		file = preferredFile;
		step = STEP_CHOOSE;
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
			body.add(WrapText.small("No 1.x history to upgrade.", Theme.MUTED));
		}
		else if (choosing(s))
		{
			wizard(s);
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
		return s.getPreview() != null
			&& (s.getState() == MigrationStatus.State.WIZARD || s.getState() == MigrationStatus.State.REVIEW);
	}

	/** Puts the step's buttons in the pinned bottom bar. */
	private void footer(FlatButton back, FlatButton primary)
	{
		JPanel row = new JPanel(new java.awt.GridLayout(1, 2, 8, 0));
		row.setOpaque(false);
		row.add(back);
		row.add(primary);
		bottom.add(row, BorderLayout.CENTER);
		bottom.setVisible(true);
	}

	static String label(MigrationStatus s)
	{
		String name = s.getDisplayName() == null ? s.getV1File() : s.getDisplayName();
		switch (s.getState())
		{
			case QUEUED:
				return name + UiFormat.DOT + "waiting its turn";
			case WAITING:
				return name + UiFormat.DOT + "upgrades at its next login";
			case RUNNING:
				return name + UiFormat.DOT + "building…";
			case WIZARD:
				return name + UiFormat.DOT + "set up needed";
			case REVIEW:
				return name + UiFormat.DOT + "review ready";
			case MIGRATED:
				return name + UiFormat.DOT + "ready";
			case CONFIRMED:
				return name + UiFormat.DOT + "ready, confirmed";
			case FAILED:
			default:
				return name + UiFormat.DOT + "couldn't finish";
		}
	}

	// ------------------------------------------------------------------ states (mockup 05-D)

	private void state(MigrationStatus s)
	{
		String name = s.getDisplayName();
		switch (s.getState())
		{
			case QUEUED:
			case RUNNING:
			{
				Stack card = Ui.card(Theme.CARD, Theme.RULE, 6, 6);
				card.add(new Txt(Theme.bold(), Theme.TEXT).text("Building ledger…"));
				card.add(new ProgressLine(s.getProgress() < 0 ? -1 : s.getProgress()));
				String counts = s.getTotal() > 0 ? UiFormat.qty(s.getDone()) + " of " + UiFormat.qty(s.getTotal()) + " offers"
					: (s.getState() == MigrationStatus.State.QUEUED ? "Waiting for the other accounts" : "Reading your 1.x file");
				card.add(WrapText.small(counts, Theme.LIGHT));
				card.add(WrapText.small("You can keep flipping. New offers are added when it's done.", Theme.MUTED));
				body.add(card);
				break;
			}
			case WAITING:
			{
				Stack card = Ui.card(Theme.INFO_BG, Theme.INFO_EDGE, 6, 6);
				card.add(new Txt(Theme.bold(), Theme.TEXT).text(name));
				card.add(WrapText.small("Its 1.x file doesn't say which account it belongs to. The ledger is built the next time "
					+ name + " logs in" + (s.getMode() != null ? " (" + s.getMode().label() + ")" : "") + ".", Theme.LIGHT));
				body.add(card);
				break;
			}
			case MIGRATED:
			case CONFIRMED:
			{
				Stack card = Ui.card(Theme.POS_BG, Theme.POS_EDGE, 6, 6);
				card.add(new Txt(Theme.bold(), Theme.TEXT).text("Ledger ready"));
				String how = s.getMode() == MigrationMode.HYBRID
					? "Past results are kept as 1.x showed them; new rules apply from then on."
					: s.getMode() == MigrationMode.FRESH ? "Started fresh: your 1.x history stays readable as an archive."
					: "All history recalculated with the new rules.";
				card.add(WrapText.small(how, Theme.LIGHT));
				body.add(card);
				Stack total = new Stack(2, Theme.BG);
				total.add(new Txt(Theme.regular(), Theme.LABEL).text("Total profit").align(javax.swing.SwingConstants.CENTER));
				total.add(new Txt(Theme.bold(), Theme.profit(s.getV2AllTime())).text(UiFormat.gp(s.getV2AllTime()) + " gp")
					.align(javax.swing.SwingConstants.CENTER));
				total.add(Txt.small(UiFormat.gp(s.getV1AllTime()) + " in 1.x", Theme.MUTED).align(javax.swing.SwingConstants.CENTER));
				body.add(total);
				body.add(WrapText.small("Your 1.x file is kept as it was at the upgrade. Before going back to 1.x, Settings › Data"
					+ " can write your 2.0 trades into it." + (s.getState() == MigrationStatus.State.CONFIRMED ? ""
					: " \"Review…\" there shows the other ways to count this history."), Theme.MUTED));
				break;
			}
			case FAILED:
			default:
			{
				Stack card = Ui.card(Theme.BANNER_BG, Theme.BANNER_EDGE, 6, 6);
				card.add(new Txt(Theme.bold(), Theme.WARN).text("Couldn't finish"));
				card.add(WrapText.small(s.isOpen()
					? "2.0 records this account from an empty history meanwhile, and your 1.x file is kept: Retry rebuilds from it."
					: "Nothing is lost: your 1.x file is kept.", Theme.TEXT));
				if (s.getError() != null)
				{
					card.add(WrapText.small(s.getError(), Theme.MUTED));
				}
				card.add(Ui.buttons(FlatButton.link("Retry", () -> model.retry(s.getV1File())),
					FlatButton.link("Copy details", () -> Toolkit.getDefaultToolkit().getSystemClipboard()
						.setContents(new StringSelection(s.getDetails() == null ? String.valueOf(s.getError()) : s.getDetails()), null))));
				body.add(card);
			}
		}
	}

	// ------------------------------------------------------------------ wizard (mockup 05-A/B/C)

	private void wizard(MigrationStatus s)
	{
		MigrationPreview p = s.getPreview();
		if (mode == null)
		{
			mode = p.recommendRecalc() ? MigrationMode.RECALC : MigrationMode.HYBRID;
		}
		// "Set up 2.0 for account Big" + "179K orders in its 1.x history": the name is said to be an account
		body.add(new Txt(Theme.bold(), Theme.TEXT).text("Set up 2.0 for account " + (s.getDisplayName() == null ? s.getV1File() : s.getDisplayName())));
		body.add(Txt.small(UiFormat.qty(p.getOrders()) + " orders in its 1.x history", Theme.LIGHT));
		boolean carry = mode != MigrationMode.RECALC && !p.getUnsold().isEmpty();
		if (step == STEP_CHOOSE)
		{
			body.add(stepper(1, carry));
			body.add(header("How should 2.0 treat your past?"));
			body.add(WrapText.small(s.getState() == MigrationStatus.State.REVIEW
				? "Nothing changes until you apply. Applying rebuilds this history from the 1.x file; trades made in 2.0 since are kept."
				: "You'll see the new numbers before anything changes.", Theme.MUTED));
			// the recommended choice first, with a "Recommended" chip on its title line
			JComponent hybrid = choice(MigrationMode.HYBRID, "Keep past, new from now",
				"Profit before today stays exactly as 1.x shows it (marked \"1.x\"). New rules from today on.", !p.recommendRecalc());
			JComponent recalc = choice(MigrationMode.RECALC, "Recalculate everything",
				"Re-match all history with the new rules. Old totals will change; you'll see by how much.", p.recommendRecalc());
			body.add(p.recommendRecalc() ? recalc : hybrid);
			body.add(p.recommendRecalc() ? hybrid : recalc);
			body.add(choice(MigrationMode.FRESH, "Start fresh",
				"Empty ledger from today. You pick which items you still own. History stays viewable as an archive.", false));
			Stack note = Ui.card(Theme.INFO_BG, Theme.INFO_EDGE, 4, 6);
			note.add(WrapText.small("Your 1.x file is never changed by this. You can review this choice later (Settings › Data).", Theme.TEXT));
			body.add(note);
			footer(FlatButton.ghost("Later", () ->
			{
				java.awt.Window w = javax.swing.SwingUtilities.getWindowAncestor(this);
				if (w != null)
				{
					w.setVisible(false);
				}
			}), FlatButton.primary("Next: Preview", () -> go(STEP_PREVIEW)));
			return;
		}
		if (step == STEP_PREVIEW)
		{
			body.add(stepper(2, carry));
			body.add(header("What changes"));
			if (oldStock == OldStock.Answer.USED && p.getOldStock() != null && p.getOldStock().usedUpOutOfScale(p.getV2AllTime()))
			{
				oldStock = OldStock.Answer.LATER; // not offered for this account
			}
			OldStock.Answer old = mode == MigrationMode.RECALC ? oldStock : OldStock.Answer.LATER;
			body.add(previewTable(p, old));
			if (mode == MigrationMode.RECALC && p.getOldStock() != null)
			{
				body.add(oldStockRow(p.getOldStock(), p.getV2AllTime()));
			}
			if (p.getMissingBuyQty() > 0)
			{
				Stack c = Ui.card(Theme.CARD, Theme.RULE, 4, 6);
				c.add(Ui.row(Txt.small("Sales without a buy", Theme.LABEL), null,
					Txt.small(UiFormat.qty(p.getMissingBuyItems()) + " items", Theme.TEXT), 4));
				c.add(WrapText.small("1.x counted them at 0 cost. 2.0 keeps them out of profit until you say what they cost.", Theme.MUTED));
				body.add(c);
			}
			if (!p.getBiggest().isEmpty())
			{
				body.add(new SectionHeader("Biggest changes in profit"));
				for (MigrationPreview.ItemChange c : p.getBiggest())
				{
					// old -> new in neutral colours; only the signed change is coloured (a smaller total isn't "good")
					long delta = c.getV2() - c.getV1();
					Txt t = Txt.small("", Theme.TEXT).right();
					t.segs(Seg.of(UiFormat.gp(c.getV1()) + " -> " + UiFormat.gp(c.getV2()) + "  ", Theme.LIGHT),
						Seg.of(UiFormat.signedGp(delta), Theme.profit(delta)));
					body.add(Ui.row(Txt.small(name(c.getItemId()), Theme.TEXT), null, t, 6));
				}
				if (p.getMoreItems() > 0)
				{
					body.add(Txt.small(UiFormat.qty(p.getMoreItems()) + " more items change by less than these", Theme.MUTED));
				}
			}
			body.add(WrapText.small(mode == MigrationMode.RECALC ? "You chose: recalculate everything. \"After apply\" is what you'll see."
				: mode == MigrationMode.HYBRID ? "You chose: keep past. Your totals stay at the 1.x numbers; new rules count from today. "
				+ "\"If recalc.\" is only for comparison."
				: "You chose: start fresh. Profit starts at 0 today; the history stays viewable as an archive.", Theme.LIGHT));
			// the button says what happens next: another step, or the change itself
			footer(FlatButton.ghost("Back", () -> go(STEP_CHOOSE)),
				carry ? FlatButton.primary("Next: Still own?", () -> go(STEP_CARRY)) : FlatButton.primary("Apply", this::apply));
			return;
		}
		body.add(stepper(3, true));
		body.add(header("Which of these do you still own?"));
		body.add(WrapText.small("Items 1.x thinks you never sold. Tick what you still have; it becomes your starting stock. "
			+ "The rest goes to Review later (Unresolved › Older than 2.0).", Theme.MUTED));
		long carriedCost = 0;
		int carriedItems = 0;
		for (MigrationPreview.Unsold u : p.getUnsold())
		{
			if (ticked.containsKey(u.getItemId()))
			{
				carriedCost += u.getCost();
				carriedItems++;
			}
		}
		List<MigrationPreview.Unsold> unsold = p.getUnsold();
		for (MigrationPreview.Unsold u : unsold.subList(0, Math.min(shown, unsold.size())))
		{
			boolean on = ticked.containsKey(u.getItemId());
			JCheckBox box = Ui.check(new JCheckBox());
			box.setSelected(on);
			box.setToolTipText(on ? "Untick: it waits in Unresolved instead" : "Tick if you still have it");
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
			text.add(Txt.small(UiFormat.qty(u.getQty()) + UiFormat.DOT + UiFormat.gp(u.getCost()) + UiFormat.DOT
				+ UiFormat.approxDuration(System.currentTimeMillis() - u.getNewestAt()), Theme.MUTED));
			JPanel row = Ui.row(box, text, null, 4);
			row.setBackground(Theme.CARD);
			row.setOpaque(true);
			body.add(row);
			// the sidebar's words for the three kinds of holdings (Holdings, Move to…, item page); every row has the
			// chips, greyed until ticked, so ticking one doesn't push the list down
			ChipBar<Pool> pools = new ChipBar<Pool>().add(Pool.FLIP, MoveTarget.FLIP.label).add(Pool.MERCH, MoveTarget.INVEST.label)
				.add(Pool.PERSONAL, MoveTarget.KEPT.label);
			pools.setSelected(ticked.get(u.getItemId()));
			pools.onSelect(v -> ticked.put(u.getItemId(), v));
			pools.setEnabled(on);
			pools.setFocusable(on);
			pools.setToolTipText(on ? null : "Tick it first");
			body.add(Ui.row(Txt.small("to", on ? Theme.MUTED : Theme.FAINT), pools, null, 4));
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
		body.add(Ui.row(Txt.small("Carry in", Theme.LABEL), null,
			Txt.small(carriedItems + (carriedItems == 1 ? " item" : " items") + UiFormat.DOT + UiFormat.gp(carriedCost), Theme.TEXT), 4));
		body.add(Ui.row(Txt.small("Not ticked", Theme.LABEL), null, Txt.small("wait in Unresolved › Older than 2.0", Theme.TEXT), 4));
		footer(FlatButton.ghost("Back", () -> go(STEP_PREVIEW)), FlatButton.primary("Apply", this::apply));
	}

	/**
	 * The step list, always three steps so it never changes under you: Choose, Preview, Still own?. When the choice
	 * carries nothing in, the third step stays visible, greyed, and says it isn't needed (not a bare "Skipped").
	 */
	private JComponent stepper(int current, boolean carry)
	{
		Stepper st = new Stepper().set(current, "Choose", "Preview", carry ? "Still own?" : "Still own? (not needed)");
		return carry ? st : st.skip(3);
	}


	private JComponent header(String title)
	{
		return new SectionHeader(title);
	}

	private JComponent choice(MigrationMode m, String title, String text, boolean recommended)
	{
		Stack c = new Stack(1, Theme.CARD);
		Txt t = new Txt(Theme.regular(), Theme.TEXT).text(title);
		c.add(recommended ? Ui.row(t, null, new RecommendedChip(), 6) : t);
		c.add(WrapText.small(text, Theme.MUTED));
		RadioCard card = new RadioCard(c, () -> mode == m, () ->
		{
			mode = m;
			refresh(true);
		});
		card.setBackground(Theme.CARD);
		return card;
	}

	/** One answer for the whole group of items bought over a year ago never sold (W4: answers at upgrade time). */
	private JComponent oldStockRow(OldStock.Summary o, long allTime)
	{
		Stack c = Ui.card(Theme.CARD, Theme.RULE, 4, 6);
		// the facts first, on their own line; one short instruction under them
		c.add(Txt.small("Bought over a year ago, never sold", Theme.LABEL));
		c.add(new Txt(Theme.regular(), Theme.TEXT).text(UiFormat.qty(o.getItems()) + " items" + UiFormat.DOT + "cost " + UiFormat.gp(o.getCost())));
		c.add(WrapText.small("One answer for all of them, now or later.", Theme.MUTED));
		boolean usedUp = !o.usedUpOutOfScale(allTime);
		c.add(oldStockChoice(OldStock.Answer.KEEP, "Keep as stock", "They stay in Flip stock; you won't be asked about them."));
		c.add(oldStockChoice(OldStock.Answer.CLOSE, "Sold or used elsewhere",
			"Closed with no profit change."));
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
		c.add(oldStockChoice(OldStock.Answer.LATER, "Decide later", "They wait in Unresolved › Older than 2.0."));
		if (o.getPartsItems() > 0)
		{
			c.add(WrapText.small("Not in it: " + UiFormat.qty(o.getPartsQty()) + " recipe parts (" + UiFormat.qty(o.getPartsItems())
				+ (o.getPartsItems() == 1 ? " item" : " items") + ", cost " + UiFormat.gp(o.getPartsCost())
				+ "). Unresolved matches them to their sales.", Theme.MUTED));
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
		// "Now" and "After apply" are what you'll see; in keep-past mode the past keeps its v1 number, so "After apply"
		// repeats it and the recalculated figure is only a greyed comparison ("If recalculated")
		Stack t = Ui.card(Theme.CARD, Theme.RULE, 4, 6);
		boolean keep = mode == MigrationMode.HYBRID;
		boolean fresh = mode == MigrationMode.FRESH;
		JPanel head = new JPanel(new java.awt.GridLayout(1, keep ? 4 : 3, 6, 0));
		head.setOpaque(false);
		head.add(Txt.small("", Theme.MUTED));
		head.add(Txt.small("Now", Theme.MUTED).right());
		head.add(Txt.small("After apply", Theme.TEXT).right());
		if (keep)
		{
			head.add(Txt.small("If recalc.", Theme.FAINT).right());
		}
		t.add(head);
		for (MigrationPreview.Row r : p.getPeriods())
		{
			boolean count = "Flips".equals(r.getLabel());
			String v1 = count ? UiFormat.qty(r.getV1()) : UiFormat.gp(r.getV1());
			long n = p.v2With(r, old);
			String v2 = count ? UiFormat.qty(n) : UiFormat.gp(n);
			long after = keep ? r.getV1() : fresh ? 0 : n;
			String a = count ? UiFormat.qty(after) : UiFormat.gp(after);
			JPanel row = new JPanel(new java.awt.GridLayout(1, keep ? 4 : 3, 6, 0));
			row.setOpaque(false);
			row.add(Txt.small(r.getLabel(), Theme.LABEL));
			row.add(Txt.small(v1, Theme.LIGHT).right());
			row.add(new Txt(Theme.bold(), Theme.TEXT).text(a, count ? Theme.TEXT : Theme.profit(after)).right());
			if (keep)
			{
				row.add(Txt.small(v2, Theme.FAINT.brighter()).right());
			}
			t.add(row);
		}
		return t;
	}

	private String name(int itemId)
	{
		String n = names.apply(itemId);
		return n == null ? "Unknown item #" + itemId : n;
	}

	private void go(int s)
	{
		step = s;
		refresh(true);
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
				if (pool != null)
				{
					carry.put(u.getItemId(), new MigrationBuild.CarryIn(u.getQty(), pool));
				}
			}
		}
		model.apply(file, mode, carry, mode == MigrationMode.RECALC ? oldStock : OldStock.Answer.LATER);
		step = STEP_CHOOSE;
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

	/** For tests: picks a mode as a click on its card would. */
	void choose(MigrationMode m)
	{
		mode = m;
		refresh(true);
	}

	/** For tests: the Preview / Next / Back buttons. */
	void goTo(int s)
	{
		go(s);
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

	static final int TEST_STEP_PREVIEW = STEP_PREVIEW;
	static final int TEST_STEP_CARRY = STEP_CARRY;

	/** For tests: the visible text, top to bottom. */
	/** For tests: opens the "Why?" of a "Used up" that isn't offered. */
	void openUsedUpWhy()
	{
		if (usedUpWhy != null)
		{
			usedUpWhy.setOpen(true);
		}
	}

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
			else if (k instanceof RecommendedChip)
			{
				out.add("[Recommended]");
			}
			else if (k instanceof Stepper)
			{
				out.add(((Stepper) k).text());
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

	/** "Recommended" on the title line of the advised choice: a green-edged tag, so it isn't buried in body text. */
	static final class RecommendedChip extends javax.swing.JComponent
	{
		RecommendedChip()
		{
			setFont(Theme.small());
			setToolTipText("What we advise for this history");
		}

		@Override
		public java.awt.Dimension getPreferredSize()
		{
			java.awt.FontMetrics fm = getFontMetrics(getFont());
			return new java.awt.Dimension(fm.stringWidth("Recommended") + 8, fm.getAscent() + fm.getDescent() + 2);
		}

		@Override
		protected void paintComponent(java.awt.Graphics g0)
		{
			java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
			try
			{
				Theme.hints(g);
				g.setColor(Theme.INFO_EDGE);
				g.drawRect(0, 0, getWidth() - 1, getHeight() - 1);
				Txt.paintSegs(g, java.util.Collections.singletonList(Seg.of("Recommended", Theme.INFO)), getFont(),
					javax.swing.SwingConstants.CENTER, 0, 0, getWidth(), getHeight());
			}
			finally
			{
				g.dispose();
			}
		}
	}
}
