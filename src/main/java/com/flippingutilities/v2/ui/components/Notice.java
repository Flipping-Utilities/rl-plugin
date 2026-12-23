package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.util.Collections;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingConstants;

/** A shape and a few words that wrap: how something does, or what is wrong with it. Hidden without words. */
public final class Notice extends JPanel
{
	private final JLabel shape = new JLabel();
	private final WrapText words = WrapText.small("", Theme.TEXT);

	public Notice()
	{
		super(new BorderLayout(5, 0));
		setOpaque(false);
		shape.setVerticalAlignment(SwingConstants.TOP);
		shape.setPreferredSize(new Dimension(13, 14));
		add(shape, BorderLayout.WEST);
		add(words, BorderLayout.CENTER);
		setVisible(false);
	}

	/** @param text null hides it */
	public Notice set(Glyph glyph, Color color, String text)
	{
		setVisible(text != null);
		if (text != null)
		{
			shape.setIcon(glyph.icon(13, color));
			words.segs(Collections.singletonList(Seg.of(text, color)));
		}
		return this;
	}

	public String text()
	{
		return isVisible() ? words.plainText() : null;
	}
}
