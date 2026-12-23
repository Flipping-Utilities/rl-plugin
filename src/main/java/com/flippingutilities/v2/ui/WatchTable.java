package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.GroupHeader;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.SortHeading;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WatchLine;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.WatchRow;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;

/**
 * The watchlist as a table in two parts that fold: starred items always first, then the ones traded lately. Both are in
 * the same order, picked on the headings of the top part. A row opens in place for the numbers behind it.
 */
final class WatchTable extends Stack
{
	/** From this age a price is flagged and its margin no longer counts as good news. */
	static final long OLD_PRICE_MS = MarketPrices.OLD_MS;
	/** Above a heading, which makes its headings 20 px to press. */
	private static final int AIR = 4;
	/** Keys of the two headers among the item ids. */
	private static final int STARRED = -1;
	private static final int RECENT = -2;

	/** One part's heading: its title folds it, its columns sort the whole table. */
	private final class Part
	{
		final GroupHeader header;
		final SortHeading volume = new SortHeading("Vol 24h", "Traded in the last 24 hours. Click: most traded first, what you can't buy now last; again: latest first",
			() -> sort(WatchOrder.Sort.VOLUME));
		final SortHeading margin = new SortHeading("Margin", "Wiki sell minus buy price, after tax. Click: highest first, what you can't buy now last; again: latest first",
			() -> sort(WatchOrder.Sort.MARGIN));

		Part(Glyph glyph, String title, Runnable fold)
		{
			header = new GroupHeader(glyph, title, Theme.TEXT).air(AIR)
				.column(margin, w -> WatchLine.marginRight(w) - SortHeading.MARK_W).column(volume, w -> WatchLine.volumeRight(w) - SortHeading.MARK_W);
			header.onPress(fold);
		}

		/** @param shown false while folded: there is nothing below to name */
		void columns(boolean shown)
		{
			volume.setVisible(shown);
			margin.setVisible(shown);
			volume.setOn(ctl.state().watchSort() == WatchOrder.Sort.VOLUME);
			margin.setOn(ctl.state().watchSort() == WatchOrder.Sort.MARGIN);
		}
	}

	private final SidebarController ctl;
	private final Nav nav;
	private final Part starred;
	private final Part recent;
	/** Headers and items in one list, so starring an item moves its row and keeps the component, focus and all. */
	private final KeyedList<Integer, Integer, JComponent> lines = new KeyedList<>(this, k -> k, this::create, this::bindLine);
	private final Map<Integer, WatchRow> items = new HashMap<>();
	private final WatchOrder order = new WatchOrder();
	/** Whether a row may be aimed at now (tests replace it: there is no pointer without a screen). */
	BooleanSupplier pointed = this::pointedAt;
	private List<WatchRow> rows = Collections.emptyList();
	private boolean live;
	private long now;
	private String player;

	WatchTable(SidebarController ctl, Nav nav)
	{
		super(1);
		this.ctl = ctl;
		this.nav = nav;
		starred = new Part(Glyph.STAR, "Starred", () ->
		{
			ctl.state().setStarredFolded(!ctl.state().isStarredFolded());
			picked();
		});
		recent = new Part(Glyph.CLOCK, "Recent", () ->
		{
			ctl.state().setRecentFolded(!ctl.state().isRecentFolded());
			picked();
		});
	}

	private void sort(WatchOrder.Sort by)
	{
		ctl.state().setWatchSort((ctl.state().watchSort() == by ? WatchOrder.Sort.RECENT : by).name());
		order.reset();
		picked();
	}

	private void picked()
	{
		ctl.save();
		bind(rows, live, now, player);
	}

	/**
	 * @param live the shown account is the one playing: only then is what is left of a GE limit known
	 * @param player whose limits these are when all accounts show together, else null
	 */
	void bind(List<WatchRow> rows, boolean live, long now, String player)
	{
		this.player = player;
		this.rows = rows;
		this.live = live;
		this.now = now;
		items.clear();
		if (!pointed.getAsBoolean())
		{
			// nobody is aiming at a row: the order may follow the prices
			order.reset();
		}
		List<WatchRow> sorted = order.apply(rows, ctl.state().watchSort(), this::outOfReach);
		List<Integer> keys = new ArrayList<>();
		addPart(keys, sorted, STARRED, starred.header, ctl.state().isStarredFolded());
		addPart(keys, sorted, RECENT, recent.header, ctl.state().isRecentFolded());
		starred.columns(!ctl.state().isStarredFolded());
		recent.columns(!ctl.state().isRecentFolded());
		lines.update(keys);
	}

	/** The pointer is over the table (there is none to ask for while it isn't on screen). */
	private boolean pointedAt()
	{
		return isShowing() && getMousePosition(true) != null;
	}

	private void addPart(List<Integer> keys, List<WatchRow> sorted, int key, GroupHeader header, boolean folded)
	{
		int n = 0;
		int at = keys.size();
		for (WatchRow r : sorted)
		{
			if (r.isStarred() == (key == STARRED))
			{
				n++;
				if (!folded)
				{
					items.put(r.getItemId(), r);
					keys.add(r.getItemId());
				}
			}
		}
		if (n > 0)
		{
			keys.add(at, key);
			header.count(n).open(!folded);
		}
	}

	private JComponent create(int key)
	{
		return key == STARRED ? starred.header : key == RECENT ? recent.header : new Row();
	}

	private void bindLine(JComponent c, int key)
	{
		if (c instanceof Row)
		{
			((Row) c).bind(items.get(key));
		}
	}

	/** The row of an item, or null when it isn't shown (tests). */
	Row row(int itemId)
	{
		return (Row) lines.get(itemId);
	}

	GroupHeader starredHeader()
	{
		return starred.header;
	}

	SortHeading marginHeading()
	{
		return starred.margin;
	}

	private static boolean old(WatchRow w, long now)
	{
		return w.getPricesAt() != null && now - w.getPricesAt() >= OLD_PRICE_MS;
	}

	/** Not something to buy now: its limit is hit, or its price is old or missing. A sort by numbers puts it last. */
	private boolean outOfReach(WatchRow w)
	{
		Long left = left(w);
		return left != null && left == 0 || w.getMargin() == null || old(w, now);
	}

	/** Units still to buy in this window, the whole limit when none were bought; null without a known limit. */
	private Long left(WatchRow w)
	{
		if (w.getLimit() == null || w.getLimit() <= 0)
		{
			return null;
		}
		int used = !live || w.getLimitUsed() == null ? 0 : w.getLimitUsed();
		return (long) Math.max(0, w.getLimit() - used);
	}

	private static Txt value()
	{
		return Txt.small("", Theme.TEXT).right();
	}

	private static Txt label(String text)
	{
		return Txt.small(text, Theme.DETAIL);
	}

	/** A watched item: its line of the table and, when open, the numbers behind it. */
	final class Row extends Stack
	{
		final WatchLine head = new WatchLine(ctl.sources().getIcons());
		final Stack detail = new Stack(0, Theme.CARD_EXPANDED);
		private final Txt pricesLabel = label("");
		private final Txt prices = value();
		private final Txt margin = value();
		private final Txt held = value();
		private final Txt breakEven = value();
		private final Txt ifSold = value();
		private final Txt lastFlip = value();
		private final Txt volume = value();
		private final Txt limit = value();
		private final Txt limitLabel = label("");
		private final JPanel heldRow = Ui.kv(label("You hold"), held);
		private final JPanel breakEvenRow = Ui.kv(label("Break-even sell"), breakEven);
		private final JPanel ifSoldRow = Ui.kv(label("If sold at wiki now"), ifSold);
		private final FlatButton code = FlatButton.ghost("GE search code…", this::code);
		private WatchRow row;

		private void code()
		{
			SearchCode.ask(code, ctl, row.getItemId(), row.getItemName());
		}

		Row()
		{
			super(0);
			add(head);
			add(detail);
			detail.setBorder(new CompoundBorder(new MatteBorder(0, 2, 0, 0, Theme.SELECT), new EmptyBorder(4, 6, 6, 6)));
			detail.add(Ui.kv(pricesLabel, prices));
			detail.add(Ui.kv(label("Margin after tax"), margin));
			detail.add(heldRow);
			detail.add(breakEvenRow);
			detail.add(ifSoldRow);
			detail.add(Ui.kv(label("Last flip"), lastFlip));
			detail.add(Ui.kv(label("Traded in 24h"), volume));
			detail.add(Ui.kv(limitLabel, limit));
			detail.add(Ui.spacer(4));
			detail.add(FlatButton.outline("Open item page", () -> nav.openItem(row.getItemId(), row.getItemName())));
			detail.add(code);
			detail.setVisible(false);
			head.onPress(() ->
			{
				ctl.state().toggleExpanded(row.getItemId());
				ctl.save();
				showDetail();
			});
			head.onStar(ctl.sources().getActions().supports(SidebarActions.Kind.STAR) ? this::star : null);
		}

		private void star()
		{
			WatchRow w = row;
			ctl.act(() -> ctl.sources().getActions().setStarred(ctl.scope(), w.getItemId(), w.getItemName(), !w.isStarred()));
		}

		private void showDetail()
		{
			boolean open = ctl.state().getExpandedWatch().contains(row.getItemId());
			if (detail.isVisible() != open)
			{
				detail.setVisible(open);
				revalidate();
			}
		}

		private void bind(WatchRow w)
		{
			row = w;
			code.setVisible(w.isStarred() && ctl.sources().getActions().supports(SidebarActions.Kind.STAR));
			Long age = w.getPricesAt() == null ? null : Long.valueOf(Math.max(0, now - w.getPricesAt()));
			boolean stale = old(w, now);
			Long left = left(w);
			String reset = !live || w.getLimitResetAt() == null || w.getLimitResetAt() <= now ? null
				: UiFormat.duration(w.getLimitResetAt() - now);
			boolean hit = left != null && left == 0;
			// green = a quote you can act on. Not green: below zero (a quote is no loss, red is for realised ones) or resting
			// on old prices (their age stands above it). Dimmed: of an item you can't buy now
			boolean good = w.getMargin() != null && w.getMargin() > 0 && !stale;
			head.set(WatchLine.Model.builder().itemId(w.getItemId()).name(w.getItemName()).starred(w.isStarred())
				.held(w.getHeld() > 0 ? "held " + UiFormat.compactQty(w.getHeld()) : "")
				.age(stale ? UiFormat.duration(age) + " old" : "")
				.volume(w.getVolume24h() == null ? UiFormat.UNKNOWN : UiFormat.compactQty(w.getVolume24h()))
				.margin(Seg.of(UiFormat.signedGp(w.getMargin()), hit ? Theme.QUIET : good ? Theme.GAIN : Theme.DETAIL))
				.left(leftWords(w, left, hit)).reset(reset).out(hit).tip(tip(w, left, reset, age)).build());
			bindDetail(w, left, reset, age, stale);
			showDetail();
		}

		private Seg leftWords(WatchRow w, Long left, boolean hit)
		{
			if (left == null)
			{
				return Seg.of("limit " + UiFormat.UNKNOWN, Theme.DETAIL);
			}
			boolean untouched = left.intValue() == w.getLimit();
			return Seg.of(hit ? "limit hit" : untouched ? "limit " + UiFormat.compactQty(left) : UiFormat.compactQty(left) + " left",
				hit ? Theme.TEXT : untouched ? Theme.DETAIL : Theme.TEXT);
		}

		private void bindDetail(WatchRow w, Long left, String reset, Long age, boolean stale)
		{
			pricesLabel.text("Buy / sell" + (age == null ? "" : age < 60_000 ? ", just now" : ", " + UiFormat.duration(age) + " ago"),
				stale ? Theme.WARN : Theme.DETAIL);
			prices.text(UiFormat.price(w.getWikiBuy()) + " / " + UiFormat.price(w.getWikiSell()));
			Double roi = w.getMargin() == null || w.getWikiBuy() == null || w.getWikiBuy() <= 0 ? null
				: Double.valueOf((double) w.getMargin() / w.getWikiBuy());
			margin.text(UiFormat.signedGp(w.getMargin()) + (roi == null ? "" : ", " + UiFormat.percent(roi) + " ROI"));
			boolean holds = w.getHeld() > 0;
			heldRow.setVisible(holds);
			breakEvenRow.setVisible(holds);
			ifSoldRow.setVisible(holds);
			held.text(UiFormat.qty(w.getHeld()) + (w.getAvgCost() == null ? "" : " at " + UiFormat.price(w.getAvgCost())));
			breakEven.text(UiFormat.price(w.getBreakEven()));
			ifSold.text(UiFormat.signedGp(w.getIfSoldNow()), Theme.profit(w.getIfSoldNow()));
			if (w.getLastFlipProfit() == null)
			{
				lastFlip.text("none yet", Theme.DETAIL);
			}
			else
			{
				lastFlip.segs(Seg.of(UiFormat.signedGp(w.getLastFlipProfit()), Theme.profit(w.getLastFlipProfit())),
					Seg.of(w.getLastFlipAt() == null ? "" : ", " + UiFormat.duration(now - w.getLastFlipAt()) + " ago", Theme.DETAIL));
			}
			volume.text(w.getVolume24h() == null ? UiFormat.UNKNOWN : UiFormat.qty(w.getVolume24h()));
			limitLabel.text(player == null ? "GE limit" : "GE limit on " + player, Theme.DETAIL);
			limit.text(left == null ? "unknown" : !live ? UiFormat.exact(w.getLimit()) + " per 4h"
				: UiFormat.compactQty(left) + " of " + UiFormat.compactQty(w.getLimit()) + " left" + (reset == null ? "" : ", resets in " + reset));
		}

		private String tip(WatchRow w, Long left, String reset, Long age)
		{
			StringBuilder sb = new StringBuilder("<html>").append(w.getItemName()).append("<br>Margin after tax: ")
				.append(w.getMargin() == null ? "no wiki price" : UiFormat.exact(w.getMargin()) + " gp")
				.append(age == null ? "" : ", prices from " + UiFormat.duration(age) + " ago");
			if (left != null)
			{
				sb.append("<br>GE limit: ").append(!live ? UiFormat.exact(w.getLimit()) + " per 4 hours"
					: UiFormat.exact(left) + " of " + UiFormat.exact(w.getLimit()) + " left" + (reset == null ? "" : ", resets in " + reset));
			}
			return sb.append("<br>Click for more</html>").toString();
		}
	}
}
