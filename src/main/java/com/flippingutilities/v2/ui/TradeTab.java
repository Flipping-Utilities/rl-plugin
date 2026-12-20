package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.ItemRow;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.StatStrip;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.FirstRunState;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.TradeSnapshot;
import com.flippingutilities.v2.ui.model.WatchRow;
import java.awt.Color;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;

/**
 * Trade tab (mockup 07-A): session strip, 8 compact slot rows with a state shape, and the watchlist of recent and
 * starred items as 1-line rows that expand in place. Replaces the ~300 px flipping cards and the old slots tab.
 */
public class TradeTab extends Screen
{
	private final FirstRunCards firstRun;
	private final StatStrip strip = new StatStrip("Session", "gp/h", "Today");
	private final SectionHeader slotsHeader = new SectionHeader("Slots");
	private final List<ItemRow> slotRows = new ArrayList<>();
	private final ItemRow emptySlots = new ItemRow(null);
	private final WrapText loggedOut = WrapText.small("Log in to see your GE offers here, with what each would make if it filled.", Theme.DIM);
	private final SectionHeader watchHeader = new SectionHeader("Watchlist").note("recent +").noteGlyph(Glyph.STAR);
	private final Stack watchList = new Stack(Theme.GAP);
	private final WrapText watchEmpty = WrapText.small("Items you trade or star show up here, with their margin, what you hold and your GE limit. "
		+ "Search any item above to look it up.", Theme.DIM);
	private final KeyedList<Integer, WatchRow, WatchRowView> watch;
	private TradeSnapshot snapshot = TradeSnapshot.EMPTY;
	/** What the slot shapes mean, shown above the slots until dismissed (then it lives on About). */
	private final Stack legend = Ui.card(Theme.CARD, Theme.RULE, 4, 6);

	public TradeTab(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		firstRun = new FirstRunCards(ctl, nav);
		body.add(firstRun.notices);
		body.add(firstRun.whatsNew);
		body.add(firstRun.setup);
		body.add(firstRun.banner);
		body.add(firstRun.bannerNote);
		body.add(strip);
		body.add(slotsHeader);
		buildLegend();
		body.add(legend);
		for (int i = 0; i < 8; i++)
		{
			ItemRow r = new ItemRow(ctl.sources().getIcons());
			slotRows.add(r);
			body.add(r);
		}
		body.add(emptySlots);
		body.add(loggedOut);
		body.add(watchHeader);
		body.add(watchEmpty);
		body.add(watchList);
		watch = new KeyedList<>(watchList, WatchRow::getItemId, w -> new WatchRowView(), WatchRowView::bind);
		loggedOut.setVisible(false);
		watchEmpty.setVisible(false);
	}

	private void buildLegend()
	{
		javax.swing.JLabel close = new javax.swing.JLabel(Glyph.CROSS.icon(9, Theme.LIGHT));
		close.setToolTipText("Hide (it stays on About)");
		close.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
		close.addMouseListener(new java.awt.event.MouseAdapter()
		{
			@Override
			public void mouseReleased(java.awt.event.MouseEvent e)
			{
				ctl.state().setSlotLegendSeen(true);
				ctl.save();
				legend.setVisible(false);
				body.revalidate();
			}
		});
		legend.add(Ui.row(Txt.small("What the shapes mean", Theme.LIGHT), null, close, 4));
		javax.swing.JPanel grid = new javax.swing.JPanel(new java.awt.GridLayout(2, 2, 6, 1));
		grid.setOpaque(false);
		grid.add(legendCell(Glyph.CHECK, Theme.GREEN, "best price"));
		grid.add(legendCell(Glyph.OUTBID, Theme.RED, "outbid"));
		grid.add(legendCell(Glyph.PAUSE, Theme.YELLOW, "idle, no fills"));
		grid.add(legendCell(Glyph.DONE, Theme.CYAN, "done: collect"));
		legend.add(grid);
		legend.add(WrapText.small("B / S: buy or sell offer.", Theme.LIGHT));
		legend.setVisible(!ctl.state().isSlotLegendSeen());
	}

	private static javax.swing.JPanel legendCell(Glyph glyph, java.awt.Color color, String text)
	{
		javax.swing.JLabel l = new javax.swing.JLabel(glyph.icon(11, color));
		l.setPreferredSize(new java.awt.Dimension(14, 14));
		return Ui.row(l, Txt.small(text, Theme.TEXT), null, 3);
	}

	@Override
	public void refresh()
	{
		long now = ctl.sources().now();
		ctl.load("trade", () -> ctl.sources().getLive().trade(ctl.scope(), now), s -> bind(s, now));
		ctl.load("firstRun", () -> ctl.sources().getMigration().firstRun(ctl.scope()), this::bindFirstRun);
	}

	private void bindFirstRun(FirstRunState s)
	{
		firstRun.bind(s);
		body.revalidate();
	}

	void bind(TradeSnapshot s, long now)
	{
		snapshot = s;
		strip.set(0, s.getSession().getSessionProfit() == 0 ? "0" : UiFormat.signedGp(s.getSession().getSessionProfit()),
			Theme.profit(s.getSession().getSessionProfit()), "Profit since the session started (login or Reset session)");
		strip.set(1, UiFormat.gp(s.getSession().getGpPerHour()), Theme.TEXT, "Session profit per hour logged in");
		strip.set(2, UiFormat.signedGp(s.getSession().getToday()), Theme.profit(s.getSession().getToday()), "Profit today, all sessions");
		slotsHeader.set("Slots", s.isLive() ? s.activeSlots() + "/8 active" : "last seen");
		legend.setVisible(!ctl.state().isSlotLegendSeen() && s.activeSlots() > 0);
		// empty slots fold into one line ("2 empty slots"; all 8: where to start), so offers stay on top
		int empty = 0;
		for (int i = 0; i < 8; i++)
		{
			SlotRow row = i < s.getSlots().size() ? s.getSlots().get(i) : SlotRow.empty(i);
			bindSlot(slotRows.get(i), row, now);
			slotRows.get(i).setVisible(!row.isEmpty());
			empty += row.isEmpty() ? 1 : 0;
		}
		loggedOut.setVisible(!s.isLive() && s.activeSlots() == 0);
		emptySlots.setDashed(empty == 8 ? "8 empty slots: place an offer on the GE" : empty == 1 ? "1 empty slot" : empty + " empty slots");
		emptySlots.setVisible(empty > 0 && !loggedOut.isVisible());
		watchEmpty.setVisible(s.getWatchlist().isEmpty());
		watch.update(s.getWatchlist());
	}

	void bindSlot(ItemRow r, SlotRow s, long now)
	{
		if (s.isEmpty())
		{
			r.setDashed("empty slot");
			r.setGlyph(null, null);
			r.onClick(null);
			r.setToolTipText(null);
			return;
		}
		r.setDashed(null);
		r.setItem(s.getItemId());
		r.setSideChip(s.isBuy() ? "B" : "S");
		r.setName(Collections.singletonList(Seg.of(s.getItemName(), Theme.TEXT)));
		String qty = UiFormat.qty(s.getFilledQty()) + "/" + UiFormat.qty(s.getTotalQty());
		Long since = s.getLastActivityAt() == null ? null : now - s.getLastActivityAt();
		Glyph glyph;
		Color color;
		List<Seg> sub;
		String tip;
		switch (s.getState())
		{
			case OUTBID:
				glyph = Glyph.OUTBID;
				color = Theme.RED;
				sub = Collections.singletonList(Seg.of("outbid by " + UiFormat.gp(s.getOutbidBy()), Theme.RED));
				tip = "Outbid by " + UiFormat.exact(s.getOutbidBy()) + " gp: the wiki price moved past your offer";
				break;
			case DONE:
				glyph = Glyph.DONE;
				color = Theme.CYAN;
				sub = Collections.singletonList(Seg.of("done · collect", Theme.CYAN));
				tip = "Finished: collect it from the GE";
				break;
			case IDLE:
				glyph = Glyph.PAUSE;
				color = Theme.YELLOW;
				sub = Collections.singletonList(Seg.of("idle " + UiFormat.duration(since) + " · " + qty, Theme.YELLOW));
				tip = "No fill for " + UiFormat.duration(since);
				break;
			case UNKNOWN:
				glyph = Glyph.UNKNOWN;
				color = Theme.LIGHT;
				sub = Collections.singletonList(Seg.of(qty + " · " + UiFormat.price(s.getListedPrice()), Theme.MUTED));
				tip = "No wiki price to compare your offer with";
				break;
			case COMPETITIVE:
			default:
				glyph = Glyph.CHECK;
				color = Theme.GREEN;
				sub = Collections.singletonList(Seg.of(s.getTotalQty() > 1000 ? qty : qty + " · " + UiFormat.price(s.getListedPrice()), Theme.MUTED));
				tip = "At or better than the wiki price";
				break;
		}
		r.setGlyph(glyph, color);
		r.setSub(sub);
		Seg right1;
		if (s.getProfitIfFilled() != null)
		{
			right1 = Seg.of(UiFormat.signedGp(s.getProfitIfFilled()), Theme.profit(s.getProfitIfFilled()));
			tip += " · " + UiFormat.signedGp(s.getProfitIfFilled()) + " if it fills";
		}
		else if (s.getState() == com.flippingutilities.v2.ui.model.SlotState.DONE)
		{
			right1 = Seg.of(UiFormat.qty(s.getFilledQty()), Theme.TEXT);
		}
		else
		{
			right1 = Seg.of(UiFormat.UNKNOWN, Theme.DIM);
		}
		r.setRight(Collections.singletonList(right1), Collections.singletonList(Seg.of(UiFormat.duration(since), Theme.DIM)));
		r.setProgress(s.getTotalQty() > 0 ? (double) s.getFilledQty() / s.getTotalQty() : null, color);
		r.setEdge(s.getState() == com.flippingutilities.v2.ui.model.SlotState.OUTBID ? Theme.OUTBID_EDGE : null);
		r.setToolTipText(tip);
		r.onClick(() -> nav.openItem(s.getItemId(), s.getItemName()));
	}

	TradeSnapshot snapshot()
	{
		return snapshot;
	}

	List<ItemRow> slotRows()
	{
		return slotRows;
	}

	KeyedList<Integer, WatchRow, WatchRowView> watch()
	{
		return watch;
	}

	/** A watchlist row: one line, expanding in place to buy/sell, break-even, if sold now, last flip. */
	final class WatchRowView extends Stack
	{
		final ItemRow head = new ItemRow(ctl.sources().getIcons());
		final Stack detail = new Stack(0, Theme.CARD_EXPANDED);
		private final Txt prices = Txt.small("", Theme.TEXT).right();
		private final Txt breakEven = Txt.small("", Theme.TEXT).right();
		private final Txt ifSold = Txt.small("", Theme.TEXT).right();
		private final Txt lastFlip = Txt.small("", Theme.TEXT).right();
		private final Txt volume = Txt.small("", Theme.TEXT).right();
		private final javax.swing.JPanel breakEvenRow;
		private final javax.swing.JPanel ifSoldRow;
		private final FlatButton star = FlatButton.link("Star", null);
		private WatchRow row;

		WatchRowView()
		{
			super(0);
			add(head);
			add(detail);
			detail.setBorder(new CompoundBorder(new MatteBorder(0, 2, 0, 0, Theme.ORANGE), new EmptyBorder(4, 6, 5, 6)));
			detail.add(Ui.kv(Txt.small("Buy / sell (wiki)", Theme.LIGHT), prices));
			breakEvenRow = Ui.kv(Txt.small("Break-even sell", Theme.LIGHT), breakEven);
			ifSoldRow = Ui.kv(Txt.small("If sold at wiki now", Theme.LIGHT), ifSold);
			detail.add(breakEvenRow);
			detail.add(ifSoldRow);
			detail.add(Ui.kv(Txt.small("Last flip", Theme.LIGHT), lastFlip));
			detail.add(Ui.kv(Txt.small("Volume (24h)", Theme.LIGHT), volume));
			FlatButton open = FlatButton.link("Open item page", () -> nav.openItem(row.getItemId(), row.getItemName()));
			javax.swing.JPanel links = Ui.row(open, null, star, 4);
			links.setBorder(new EmptyBorder(3, 0, 0, 0));
			detail.add(links);
			star.onClick(() ->
			{
				boolean to = !row.isStarred();
				ctl.act(() -> ctl.sources().getActions().setStarred(ctl.scope(), row.getItemId(), row.getItemName(), to));
			});
			head.onClick(() ->
			{
				ctl.state().toggleExpanded(row.getItemId());
				ctl.save();
				detail.setVisible(ctl.state().getExpandedWatch().contains(row.getItemId()));
				revalidate();
			});
			detail.setVisible(false);
		}

		void bind(WatchRow w)
		{
			this.row = w;
			long now = ctl.sources().now();
			head.setItem(w.getItemId());
			head.setStar(w.isStarred());
			head.setName(Collections.singletonList(Seg.of(w.getItemName(), Theme.TEXT)));
			List<Seg> sub = new ArrayList<>(Arrays.asList(Seg.of("margin ", Theme.MUTED),
				Seg.of(UiFormat.signedGp(w.getMargin()), Theme.profit(w.getMargin()))));
			if (w.getHeld() > 0)
			{
				sub.add(Seg.of(" · held " + UiFormat.qty(w.getHeld()), Theme.MUTED));
			}
			else if (w.getVolume24h() != null)
			{
				sub.add(Seg.of(" · vol " + UiFormat.compactQty(w.getVolume24h()), Theme.MUTED));
			}
			head.setSub(sub);
			Long reset = w.getLimitResetAt() == null || w.getLimitResetAt() <= now ? null : w.getLimitResetAt() - now;
			head.setRight(Collections.singletonList(Seg.of(UiFormat.limit(w.getLimitUsed(), w.getLimit()), Theme.TEXT)),
				Collections.singletonList(Seg.of(reset == null ? UiFormat.UNKNOWN : UiFormat.duration(reset), Theme.DIM)));
			head.setToolTipText("GE limit " + UiFormat.limit(w.getLimitUsed(), w.getLimit())
				+ (reset == null ? "" : ", resets in " + UiFormat.duration(reset)) + ". Click to expand");
			prices.text(UiFormat.price(w.getWikiBuy()) + " / " + UiFormat.price(w.getWikiSell()));
			breakEven.text(UiFormat.price(w.getBreakEven()));
			ifSold.text(UiFormat.signedGp(w.getIfSoldNow()), Theme.profit(w.getIfSoldNow()));
			breakEvenRow.setVisible(w.getHeld() > 0);
			ifSoldRow.setVisible(w.getHeld() > 0);
			if (w.getLastFlipProfit() == null)
			{
				lastFlip.text(UiFormat.UNKNOWN, Theme.DIM);
			}
			else
			{
				lastFlip.segs(Seg.of(UiFormat.signedGp(w.getLastFlipProfit()), Theme.profit(w.getLastFlipProfit())),
					Seg.of(w.getLastFlipAt() == null ? "" : " " + UiFormat.duration(now - w.getLastFlipAt()), Theme.DIM));
			}
			volume.text(w.getVolume24h() == null ? UiFormat.UNKNOWN : UiFormat.qty(w.getVolume24h()));
			star.setText(w.isStarred() ? "Unstar" : "Star");
			star.setVisible(ctl.sources().getActions().supports(SidebarActions.Kind.STAR));
			boolean expanded = ctl.state().getExpandedWatch().contains(w.getItemId());
			if (detail.isVisible() != expanded)
			{
				detail.setVisible(expanded);
				revalidate();
			}
		}
	}
}
