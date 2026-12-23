package com.flippingutilities.v2.ui.components;

import com.flippingutilities.ui.itemview.ItemIcons;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.util.Collections;
import java.util.List;
import javax.swing.SwingConstants;
import lombok.Builder;
import lombok.Value;

/**
 * One thing to answer, in two lines: the item and what it sold for; under it a question with what a yes does to profit,
 * and one small button, always in the same place. A press beside the button opens the row, as the arrow at the end says.
 * The list of given answers uses it too, with "Undo".
 */
public final class ReviewRow extends PressRow
{
	public static final int HEIGHT = 34;
	/** Every "Yes" is this wide, so they stand in one column; a longer word gets what it needs. */
	private static final int BUTTON_W = 34;
	private static final int BUTTON_H = 18;
	private static final int TEXT_X = ItemIconBox.WIDTH + 4;
	private static final int END = 5;
	private static final int FIRST = 13;
	private static final int SECOND = 28;
	private static final int GAP = 6;
	private static final int INDENT = 8;
	/** The arrow of a row that opens. */
	private static final int ARROW = 10;

	/** What is shown, already in words. */
	@Value
	@Builder
	public static class Model
	{
		/** 0 = no picture: the row stands for several. */
		int itemId;
		String name;
		/** "x300", or empty. */
		@Builder.Default
		String qty = "";
		/** Right of the name: "sold 1.48B". */
		@Builder.Default
		String value = "";
		/** What stands there when the name needs the room; or empty. */
		@Builder.Default
		String shortValue = "";
		/** The question, the longest wording first: the first that fits is shown. */
		List<String> asks;
		/** After the question: "+73.0M", "6h ago"; or empty. */
		@Builder.Default
		String effect = "";
		@Builder.Default
		Color effectColor = Theme.DETAIL;
		/** The button's word, or null. */
		String button;
		/** What the row says in full, for the tooltip and screen readers. */
		String full;
		/** Folds what stands under it: shown or folded; null = it doesn't. */
		Boolean open;
		/** One of those under a row that folds: it stands a little to the right. */
		boolean part;
	}

	private final ItemIconBox icon;
	private final FlatButton button = FlatButton.outline("", null);
	private boolean opens;
	private Model model;

	public ReviewRow(ItemIcons icons)
	{
		icon = new ItemIconBox(icons);
		add(icon);
		button.setVisible(false);
		add(button);
	}

	public void set(Model m)
	{
		if (m.equals(model))
		{
			return;
		}
		model = m;
		icon.show(m.itemId);
		button.setVisible(m.button != null);
		if (m.button != null)
		{
			button.setText(m.button);
			button.getAccessibleContext().setAccessibleName(m.button + ": " + m.full);
		}
		setToolTipText(m.full);
		revalidate();
		repaint();
	}

	@Override
	public void onPress(Runnable action)
	{
		super.onPress(action);
		if (opens != (action != null))
		{
			opens = action != null;
			revalidate();
		}
	}

	public Model model()
	{
		return model;
	}

	public FlatButton button()
	{
		return button;
	}

	@Override
	public String accessibleText()
	{
		return model == null ? "" : model.full + (model.open == null ? "" : model.open ? ", shown" : ", folded");
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, HEIGHT);
	}

	@Override
	public void doLayout()
	{
		icon.setBounds(1 + indent(), 1, ItemIconBox.WIDTH, HEIGHT - 2);
		int w = model == null || model.button == null ? BUTTON_W : buttonWidth();
		button.setBounds(getWidth() - w - 3 - arrowWidth(), HEIGHT - BUTTON_H - 1, w, BUTTON_H);
	}

	/** Room for the arrow beside a button; a row that folds has its arrow in front. */
	private int arrowWidth()
	{
		return opens && model != null && model.open == null ? ARROW + 1 : 0;
	}

	private int buttonWidth()
	{
		return Math.max(BUTTON_W, button.getFontMetrics(button.getFont()).stringWidth(model.button) + 16);
	}

	/** The question as it is worded in a row this wide. */
	public String ask(int width)
	{
		FontMetrics small = getFontMetrics(Theme.small());
		int room = secondEnd(width) - textX() - effectWidth(small);
		for (String a : model.asks)
		{
			if (small.stringWidth(a) <= room)
			{
				return a;
			}
		}
		return model.asks.isEmpty() ? "" : model.asks.get(model.asks.size() - 1);
	}

	private int indent()
	{
		return model != null && model.part ? INDENT : 0;
	}

	private int textX()
	{
		return TEXT_X + indent();
	}

	private int secondEnd(int width)
	{
		return width - (model.button != null ? buttonWidth() + arrowWidth() + 6 : 18);
	}

	private int effectWidth(FontMetrics small)
	{
		return model.effect.isEmpty() ? 0 : small.stringWidth(model.effect) + GAP;
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		if (model == null)
		{
			return;
		}
		g.setColor(isHover() ? Theme.HOVER : Theme.CARD);
		g.fillRect(indent(), 0, w - indent(), h);
		int textX = textX();
		if (model.open != null)
		{
			(model.open ? Glyph.CHEVRON_DOWN : Glyph.CHEVRON_RIGHT).paint(g, 11, 11, 12, Theme.TEXT);
		}
		paintName(g, w);
		FontMetrics small = g.getFontMetrics(Theme.small());
		String ask = ask(w);
		int effectW = effectWidth(small);
		// the effect is a number: it is never cut, the question gives way
		int askW = Math.min(small.stringWidth(ask), secondEnd(w) - textX - effectW);
		Txt.paintSegs(g, Collections.singletonList(Seg.of(ask, Theme.TEXT)), Theme.small(), SwingConstants.LEFT, textX,
			SECOND - small.getAscent(), askW, small.getAscent() + small.getDescent());
		if (effectW > 0)
		{
			Seg.of(model.effect, model.effectColor).paint(g, Theme.small(), textX + askW + GAP, SECOND);
		}
		if (arrowWidth() > 0)
		{
			Glyph.CHEVRON_RIGHT.paint(g, w - ARROW - 2, SECOND - 10, ARROW, Theme.TEXT);
		}
	}

	private void paintName(Graphics2D g, int w)
	{
		FontMetrics small = g.getFontMetrics(Theme.small());
		int qtyW = model.qty.isEmpty() ? 0 : small.stringWidth(model.qty) + 4;
		int free = w - END - textX() - qtyW;
		String value = model.value;
		if (!model.shortValue.isEmpty() && !ItemName.fits(g, model.name, free - small.stringWidth(value) - ItemName.GAP))
		{
			value = model.shortValue;
		}
		int valueW = small.stringWidth(value);
		int end = ItemName.paint(g, model.name, textX(), FIRST, free - (value.isEmpty() ? 0 : valueW + ItemName.GAP));
		if (qtyW > 0)
		{
			Seg.of(model.qty, Theme.DETAIL).paint(g, Theme.small(), end + 4, FIRST);
		}
		Seg.of(value, Theme.DETAIL).paint(g, Theme.small(), w - END - valueW, FIRST);
	}
}
