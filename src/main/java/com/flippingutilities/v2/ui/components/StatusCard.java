package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Graphics;
import java.util.Collections;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingConstants;
import javax.swing.border.EmptyBorder;

/**
 * "(cloud) Synced 2m ago  [Sync now]": how something does in a few big words, what to know about it, and what to do about
 * it at the right. It has an amber edge, as an offer has, when it needs a look. What else belongs to it is added below.
 */
public final class StatusCard extends Stack
{
	private static final int STRIPE = 2;
	private static final int BUTTON_W = 62;

	private final JLabel shape = new JLabel();
	private final WrapText state = new WrapText(Theme.regular(), Theme.TEXT);
	private final WrapText detail = WrapText.small("", Theme.LIGHT);
	private boolean look;

	/** @param button what to do about it, or null */
	public StatusCard(FlatButton button)
	{
		super(6, Theme.CARD);
		setBorder(new EmptyBorder(6, 8, 8, 6));
		shape.setVerticalAlignment(SwingConstants.TOP);
		shape.setBorder(new EmptyBorder(1, 0, 0, 0));
		JPanel words = Ui.row(shape, state, null, 6);
		words.setBorder(new EmptyBorder(button == null ? 1 : 4, 0, 0, 0));
		add(button == null ? words : line(words, button));
		add(detail);
	}

	/** Words with a small button at the right, as wide as the one on every other line. */
	public static JPanel line(Component words, FlatButton button)
	{
		button.setPreferredSize(new Dimension(BUTTON_W, 24));
		JPanel top = new JPanel(new BorderLayout());
		top.setOpaque(false);
		top.add(button, BorderLayout.NORTH);
		return Ui.row(null, words, top, 6);
	}

	/**
	 * @param glyph null: words only
	 * @param detail null: none
	 * @param look the player should know: amber, with an edge
	 */
	public StatusCard set(Glyph glyph, String state, String detail, boolean look)
	{
		Color color = look ? Theme.WARN : Theme.TEXT;
		shape.setIcon(glyph == null ? null : glyph.icon(14, color));
		shape.setVisible(glyph != null);
		this.state.segs(Collections.singletonList(Seg.of(state, color)));
		this.detail.setVisible(detail != null);
		this.detail.rich(detail == null ? "" : detail);
		if (look != this.look)
		{
			this.look = look;
			repaint();
		}
		return this;
	}

	@Override
	protected void paintComponent(Graphics g)
	{
		super.paintComponent(g);
		if (look)
		{
			g.setColor(Theme.WARN);
			g.fillRect(0, 0, STRIPE, getHeight());
		}
	}
}
