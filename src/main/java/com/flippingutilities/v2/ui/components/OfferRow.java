package com.flippingutilities.v2.ui.components;

import com.flippingutilities.ui.itemview.ItemIcons;
import com.flippingutilities.ui.uiutilities.Letters;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.event.MouseEvent;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/**
 * One GE offer: its slot number, picture and name, what it makes at the top right, and the time since its last fill
 * under that, always in the same place. The edge and the shape are those of the offer's state ({@link SlotLook}), as on its
 * slot in the game. An offer that needs the player is taller, with the reason on its own line and the two prices that
 * explain it.
 */
public class OfferRow extends PressRow
{
	/** The room a row has in the list. */
	public enum Form
	{
		/** Three lines and the bar. */
		LOOK(45),
		/** Two lines; nothing left to fill. */
		COLLECT(28),
		/** Two lines and the bar. */
		RUNNING(30);

		private final int height;

		Form(int height)
		{
			this.height = height;
		}
	}

	private static final int STRIPE = 3;
	private static final int NUMBER_W = 8;
	private static final int TEXT_X = STRIPE + NUMBER_W + ItemIconBox.WIDTH + 3;
	public static final int RIGHT_PAD = 3;
	/** Between the words of a line and what stands at its right end. */
	private static final int GAP = ItemName.GAP;
	/** Baselines. At least two free pixels between the tails of a line and the capitals of the next. */
	private static final int FIRST = 13;
	private static final int SECOND = 27;
	private static final int SECOND_ALERT = 28;
	private static final int THIRD = 42;
	/** The fill, across the row so two offers can be compared. Under the words: only their tails reach into it. */
	private static final int BAR = 2;
	/** The words after the state's shape. */
	private static final int WORDS_X = SlotLook.SIZE + 3;
	private static final Color TRACK = new Color(0x3c, 0x3c, 0x3c);
	private static final Color FILL = new Color(0xb8, 0xb8, 0xb8);
	/** How much of the state's colour is behind an offer that wants the player: seen from the corner of the eye, dark enough to read on. */
	private static final double TINT = 0.13;

	/** What is shown, already in words. */
	@Value
	@Builder
	public static class Model
	{
		int slot;
		int itemId;
		String name;
		SlotLook look;
		/** Why it needs the player, or null when it doesn't. */
		String alert;
		/** Side, fill and price or state: never shortened. */
		String facts;
		/** Since the last fill ("last fill 4m"), or empty when unknown or already said. */
		String ago;
		/** A shorter way to say it, for a row without the room. */
		String agoShort;
		/** What it makes, or why that is unknown. */
		List<Seg> figure;
		/** The figure without its label, for a row whose name needs the room. */
		List<Seg> bareFigure;
		/** The whole offer in one sentence, for screen readers. */
		String spoken;
		/** Filled part, or null when a bar would say nothing (finished). */
		Double progress;
		String tip;
	}

	private final ItemIconBox icon;
	private Model model;
	private Form form = Form.RUNNING;

	public OfferRow(ItemIcons icons)
	{
		icon = new ItemIconBox(icons);
		add(icon);
	}

	public void set(Model m)
	{
		if (!m.equals(model))
		{
			model = m;
			icon.show(m.itemId);
			setToolTipText(m.tip);
			repaint();
		}
	}

	public Model model()
	{
		return model;
	}

	/** Comes with the row's place in the list, not with its data: a row never grows under the pointer. */
	public void setForm(Form form)
	{
		if (form != this.form)
		{
			this.form = form;
			revalidate();
			repaint();
		}
	}

	@Override
	public String getToolTipText(MouseEvent e)
	{
		return model != null && e.getX() < STRIPE + NUMBER_W ? "GE slot " + model.slot : super.getToolTipText(e);
	}

	public String figureText()
	{
		StringBuilder sb = new StringBuilder();
		model.figure.forEach(s -> sb.append(s.getText()));
		return sb.toString();
	}

	@Override
	public String accessibleText()
	{
		if (model == null)
		{
			return "";
		}
		return model.spoken;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, form.height);
	}

	@Override
	public void doLayout()
	{
		icon.setBounds(STRIPE + NUMBER_W, 0, ItemIconBox.WIDTH, getHeight() - (form == Form.COLLECT ? 0 : BAR));
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		if (model == null)
		{
			return;
		}
		boolean done = model.look == SlotLook.DONE;
		boolean alert = model.alert != null;
		g.setColor(isHover() ? Theme.HOVER : alert || done ? SlotLook.mix(Theme.CARD, model.look.getColor(), TINT) : Theme.CARD);
		g.fillRect(0, 0, w, h);
		boolean edge = model.look != SlotLook.UNKNOWN;
		if (edge)
		{
			g.setColor(model.look.getColor());
			g.fillRect(0, 0, STRIPE, h);
		}
		if (model.progress != null)
		{
			int from = edge ? STRIPE : 0;
			g.setColor(TRACK);
			g.fillRect(from, h - BAR, w - from, BAR);
			g.setColor(FILL);
			g.fillRect(from, h - BAR, (int) Math.round((w - from) * Math.max(0, Math.min(1, model.progress))), BAR);
		}
		String slot = String.valueOf(model.slot);
		Seg.of(slot, Theme.TEXT).paint(g, Theme.small(), STRIPE + (NUMBER_W - small(g, slot) + 1) / 2, icon.getHeight() / 2 + 7);

		int right = w - RIGHT_PAD;
		List<Seg> figure = model.figure;
		int figureW = Txt.width(g, figure, Theme.small());
		if (!ItemName.fits(g, model.name, right - TEXT_X - figureW - GAP / 2))
		{
			figure = model.bareFigure;
			figureW = Txt.width(g, figure, Theme.small());
		}
		int x = right - figureW;
		for (Seg s : figure)
		{
			x = s.paint(g, Theme.small(), x, FIRST);
		}
		ItemName.paint(g, model.name, TEXT_X, FIRST, right - TEXT_X - (figureW == 0 ? 0 : figureW + GAP));

		int second = alert ? SECOND_ALERT : SECOND;
		int words = right - TEXT_X - WORDS_X;
		java.awt.FontMetrics state = g.getFontMetrics(alert ? Theme.regular() : Theme.small());
		int room = words - GAP - state.stringWidth(alert ? model.alert : model.facts);
		String ago = small(g, model.ago) <= room ? model.ago : model.agoShort;
		if (alert && small(g, ago) > room)
		{
			// the time is worth a smaller font of the state, not a cut
			room = words - GAP - small(g, model.alert);
		}
		if (!ago.isEmpty() && small(g, ago) <= room)
		{
			words -= small(g, ago) + GAP;
			Seg.of(ago, Theme.DETAIL).paint(g, Theme.small(), right - small(g, ago), second);
		}
		boolean big = alert && g.getFontMetrics(Theme.regular()).stringWidth(model.alert) <= words;
		model.look.paint(g, TEXT_X, Letters.beside(big ? Theme.regular() : Theme.small(), second, SlotLook.SIZE));
		if (alert)
		{
			Seg.of(model.alert, model.look.getText()).paint(g, big ? Theme.regular() : Theme.small(), TEXT_X + WORDS_X, second);
			if (form == Form.LOOK)
			{
				paintFacts(g, TEXT_X, THIRD);
			}
		}
		else
		{
			paintFacts(g, TEXT_X + WORDS_X, SECOND);
		}
	}

	private void paintFacts(Graphics2D g, int x, int baseline)
	{
		Seg.of(model.facts, model.look == SlotLook.DONE ? Theme.TEXT : Theme.DETAIL).paint(g, Theme.small(), x, baseline);
	}

	private static int small(Graphics2D g, String s)
	{
		return g.getFontMetrics(Theme.small()).stringWidth(s);
	}
}
