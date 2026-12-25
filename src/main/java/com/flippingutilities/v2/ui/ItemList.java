package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.ResultLine;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryGroup;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.InlineFix;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.SidebarActions;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.swing.JComponent;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;

/**
 * An item's results or GE offers, newest first: the last seven days, then by week, then by month. A heading folds its part and has its total;
 * a row opens in place for its exact figures and what can be done with it.
 */
final class ItemList extends Stack
{
	private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM", Locale.ENGLISH);
	private static final DateTimeFormatter MONTH_YEAR = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);
	private static final DateTimeFormatter DAY_MONTH = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH);

	private final SidebarController ctl;
	private final Nav nav;
	/** Asks for the list again: what is open or shown changed. */
	private final Runnable changed;
	private final Map<String, Boolean> open = new HashMap<>();
	private final Map<String, Integer> rows = new HashMap<>();
	/** Lines updated in place, so hover and focus survive a refresh. */
	private final KeyedList<String, Line, JComponent> lines;
	private String openRow;
	private List<HistoryGroup> groups = Collections.emptyList();
	private boolean allAccounts;
	private LocalDate today;
	private int itemId;
	private String itemName;

	/** A heading ("h:"), a row ("e:") or a "Show more" ("m:"): the prefix of the key fixes the kind of component. */
	private static final class Line
	{
		final String key;
		final HistoryGroup group;
		final HistoryEntry entry;

		Line(String key, HistoryGroup group, HistoryEntry entry)
		{
			this.key = key;
			this.group = group;
			this.entry = entry;
		}
	}

	ItemList(SidebarController ctl, Nav nav, Runnable changed)
	{
		super(1);
		this.ctl = ctl;
		this.nav = nav;
		this.changed = changed;
		this.lines = new KeyedList<>(this, l -> l.key, this::create, this::bindLine);
	}

	/** Another item, period or view: nothing the user opened applies any more. */
	void reset()
	{
		open.clear();
		rows.clear();
		openRow = null;
	}

	/** Adds what is open to a request. */
	ItemQuery.ItemQueryBuilder ask(ItemQuery.ItemQueryBuilder q)
	{
		return q.open(new HashMap<>(open)).rows(new HashMap<>(rows));
	}

	void bind(int itemId, String itemName, List<HistoryGroup> groups, boolean allAccounts, LocalDate today)
	{
		this.itemId = itemId;
		this.itemName = itemName;
		this.groups = groups;
		this.allAccounts = allAccounts;
		this.today = today;
		List<Line> out = new ArrayList<>();
		for (HistoryGroup g : groups)
		{
			out.add(new Line("h:" + g.getKey(), g, null));
			for (HistoryEntry e : g.getEntries())
			{
				out.add(new Line("e:" + e.getKey(), g, e));
			}
			if (g.more() > 0)
			{
				out.add(new Line("m:" + g.getKey(), g, null));
			}
		}
		lines.update(out);
		revalidate();
		repaint();
	}

	/** Opens a row, or folds it when it is open. */
	void toggle(String entryKey)
	{
		openRow = entryKey.equals(openRow) ? null : entryKey;
		bind(itemId, itemName, groups, allAccounts, today);
	}

	private JComponent create(Line l)
	{
		return l.entry != null ? new Row() : l.key.startsWith("h:") ? new ResultLine(true) : FlatButton.outline("", null);
	}

	private void bindLine(JComponent c, Line l)
	{
		if (c instanceof Row)
		{
			((Row) c).bind(l.entry);
		}
		else if (c instanceof ResultLine)
		{
			heading((ResultLine) c, l.group);
		}
		else
		{
			FlatButton more = (FlatButton) c;
			more.setText("Show " + Math.min(ItemQuery.GROUP_ROWS, l.group.more()) + " more of " + UiFormat.exact(l.group.getCount()));
			more.onClick(() ->
			{
				rows.merge(l.group.getKey(), 2 * ItemQuery.GROUP_ROWS, (a, b) -> a + ItemQuery.GROUP_ROWS);
				changed.run();
			});
		}
	}

	private void heading(ResultLine h, HistoryGroup g)
	{
		List<Seg> left = new ArrayList<>();
		left.add(Seg.of(title(g, today), Theme.TEXT));
		left.add(Seg.of("  " + UiFormat.exact(g.getCount()), Theme.LIGHT));
		List<Seg> right = new ArrayList<>();
		if (g.getProfit() != null)
		{
			right.add(Seg.of(UiFormat.signedGp(g.getProfit()), Theme.profit(g.getProfit())));
		}
		h.set(g.getNotCounted() > 0 && !g.isOpen() ? Glyph.ALERT : null, left, right, g.isOpen());
		h.onPress(() ->
		{
			open.put(g.getKey(), !g.isOpen());
			changed.run();
		});
	}

	/** "Last 7 days", "7 - 13 Dec", "November". */
	static String title(HistoryGroup g, LocalDate today)
	{
		LocalDate from = g.getFrom();
		LocalDate to = g.getTo();
		if (g.getSpan() == HistoryGroup.Span.RECENT)
		{
			return from.equals(today) ? "Today" : from.equals(today.minusDays(6)) ? "Last 7 days" : "Since " + UiFormat.day(from);
		}
		if (g.getSpan() == HistoryGroup.Span.MONTH && to.equals(from.withDayOfMonth(from.lengthOfMonth())))
		{
			return (from.getYear() == today.getYear() ? MONTH : MONTH_YEAR).format(from);
		}
		return from.equals(to) ? DAY_MONTH.format(to) : (from.getMonth() == to.getMonth() ? String.valueOf(from.getDayOfMonth()) : DAY_MONTH.format(from))
			+ " - " + DAY_MONTH.format(to);
	}

	/** One result or offer, and its figures when open. */
	private final class Row extends Stack
	{
		private final ResultLine head = new ResultLine(false);
		private final Stack detail = new Stack(0, Theme.CARD_EXPANDED);
		private HistoryEntry shown;
		private boolean shownOpen;

		Row()
		{
			super(0);
			detail.setBorder(new CompoundBorder(new MatteBorder(0, 2, 0, 0, Theme.SELECT), new EmptyBorder(3, 6, 6, 6)));
			detail.setVisible(false);
			add(head);
			add(detail);
		}

		void bind(HistoryEntry e)
		{
			boolean open = e.getKey().equals(openRow);
			head.when(UiFormat.duration(Math.max(0, ctl.sources().now() - e.getAtMs())));
			head.set(e.getKind() == HistoryKind.MISSING_BUY ? Glyph.ALERT : null, words(e, allAccounts), amount(e), open);
			head.onPress(() -> toggle(e.getKey()));
			if (open && (!shownOpen || !e.equals(shown)))
			{
				fill(e);
			}
			shown = e;
			shownOpen = open;
			detail.setVisible(open);
		}

		private void fill(HistoryEntry e)
		{
			detail.removeAll();
			for (HistoryEntry.Fact f : e.getFacts())
			{
				detail.add(Ui.kv(Txt.small(f.getLabel(), Theme.DETAIL), Txt.small(f.getValue(), Theme.TEXT).right()));
			}
			if (allAccounts && e.getAccountName() != null)
			{
				detail.add(Ui.kv(Txt.small("Account", Theme.DETAIL), Txt.small(e.getAccountName(), Theme.TEXT).right()));
			}
			if (e.getFix() != null && e.getFix().getPrompt() != null)
			{
				List<Seg> guess = new ArrayList<>(Seg.rich(e.getFix().getPrompt() == null ? "" : e.getFix().getPrompt() + "?", Theme.TEXT));
				if (e.getFix().getEffect() != null)
				{
					guess.add(Seg.of(" " + UiFormat.signedGp(e.getFix().getEffect()), Theme.profit(e.getFix().getEffect())));
				}
				detail.add(Ui.spacer(4));
				detail.add(new WrapText(Theme.small(), Theme.TEXT).segs(guess));
			}
			if (e.getKind() == HistoryKind.MISSING_BUY)
			{
				detail.add(Ui.spacer(4));
				detail.add(WrapText.small("Not in your profit: its buy isn't known.", Theme.DIM));
			}
			else if (e.getKind() == HistoryKind.BUY_COMING)
			{
				detail.add(Ui.spacer(4));
				detail.add(WrapText.small("Its buy isn't recorded yet. The profit shows once it is.", Theme.DIM));
			}
			for (FlatButton b : buttons(e))
			{
				detail.add(Ui.spacer(4));
				detail.add(b);
			}
			if (e.getLocked() != null)
			{
				detail.add(Ui.spacer(4));
				detail.add(WrapText.small(e.getLocked(), Theme.DETAIL));
			}
		}
	}

	private static List<Seg> words(HistoryEntry e, boolean allAccounts)
	{
		List<Seg> out = new ArrayList<>();
		HistoryKind k = e.getKind();
		if (k == HistoryKind.RECIPE || k == HistoryKind.REVERSE || k == HistoryKind.ALCH || k == HistoryKind.TRADED || k == HistoryKind.MADE)
		{
			out.add(Seg.of(k.tag + " ", Theme.LIGHT));
		}
		out.add(Seg.of(e.getQtyText(), k == HistoryKind.DELETED ? Theme.DIM : Theme.TEXT));
		if (e.getDetail() != null && !e.getDetail().isEmpty())
		{
			out.add(Seg.of((e.getQtyText().indexOf(' ') < 0 ? " x " : " at ").replace(" at ", k == HistoryKind.USED || k == HistoryKind.MOVED
				|| k == HistoryKind.GONE ? " " : " at ") + e.getDetail(), k == HistoryKind.DELETED ? Theme.DIM : Theme.LIGHT));
		}
		if (allAccounts && e.getAccountName() != null)
		{
			out.add(Seg.of("  " + e.getAccountName(), Theme.DIM));
		}
		return out;
	}

	private static List<Seg> amount(HistoryEntry e)
	{
		if (e.getProfit() != null)
		{
			return Collections.singletonList(Seg.of(UiFormat.signedGp(e.getProfit()), Theme.profit(e.getProfit())));
		}
		String side = e.getSideText();
		switch (e.getKind())
		{
			case MISSING_BUY:
				return Collections.singletonList(Seg.of("no buy", Theme.WARN, Theme.small()));
			case BUY_COMING:
				side = e.getKind().tag;
				break;
			case DELETED:
				side = "deleted";
				break;
			case KEPT:
				side = "kept";
				break;
			case INVEST:
				side = "invested";
				break;
			case HOLDING:
				side = "held";
				break;
			default:
		}
		return side == null || side.isEmpty() ? Collections.emptyList() : Collections.singletonList(Seg.of(side, Theme.DETAIL, Theme.small()));
	}

	/** What can be done with a row, the likeliest first. */
	List<FlatButton> buttons(HistoryEntry e)
	{
		SidebarActions actions = ctl.sources().getActions();
		List<FlatButton> out = new ArrayList<>();
		InlineFix fix = e.getFix();
		if (fix != null)
		{
			if (fix.getAcceptLabel() != null)
			{
				out.add(FlatButton.primary(fix.getAcceptLabel(), () -> ctl.act(() -> actions.acceptGuess(ctl.scope(), fix.getSuggestionKey()))));
			}
			out.add(FlatButton.outline(fix.getOtherLabel(), () -> nav.openUnresolvedDetail(fix.getSuggestionKey())));
		}
		if (e.isSwappable() && actions.supports(SidebarActions.Kind.SWAP))
		{
			out.add(FlatButton.outline("Change pairing…", () -> nav.openSwap(itemId, itemName, e.getKey())));
		}
		if (!actions.supports(SidebarActions.Kind.EDIT_TRADES))
		{
			return out;
		}
		if (e.isMakeable())
		{
			out.add(FlatButton.outline("Made from parts…", () -> nav.openMakeFrom(itemId, itemName, e.getKey())));
		}
		if (e.getKind() == HistoryKind.DELETED)
		{
			out.add(FlatButton.outline("Bring it back", () -> ctl.act(() -> actions.bringBack(itemId, e.getKey()))));
		}
		else if (e.isEditable())
		{
			out.add(FlatButton.outline(e.getKind() == HistoryKind.RECIPE ? "Not a recipe, or delete a trade…" : "Delete a trade…",
				() -> nav.openTakeBack(itemId, itemName, e.getKey())));
		}
		return out;
	}

	/** The lines as shown (tests). */
	List<String> texts()
	{
		List<String> out = new ArrayList<>();
		for (JComponent c : lines.components())
		{
			out.add(c instanceof Row ? ((Row) c).head.text() : c instanceof ResultLine ? "# " + ((ResultLine) c).text() : "+ " + ((FlatButton) c).getText());
		}
		return out;
	}

	/** The row of an entry, or null (tests). */
	JComponent row(String entryKey)
	{
		return lines.get("e:" + Objects.requireNonNull(entryKey));
	}
}
