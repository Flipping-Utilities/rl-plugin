package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.util.Collections;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;

/**
 * The header of the item page: back, the sprite, the name in the RuneScape font wrapping onto a second line instead of
 * cutting off, a line under it ("5 of 8 left, resets 2h14"), and buttons at the right.
 */
public class ItemHeader extends JPanel
{
	private final JLabel icon = new JLabel();
	private final WrapText name = new WrapText(Theme.regular(), Theme.TEXT).lineGap(1);
	private final Txt subtitle = Txt.small("", Theme.DIM);
	private final JPanel east = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));

	public ItemHeader(Runnable onBack)
	{
		super(new BorderLayout(3, 0));
		setOpaque(false);
		setBorder(new EmptyBorder(4, Theme.PAD - 3, 2, Theme.PAD - 2));
		IconButton back = new IconButton(18, 32, 14).set(Glyph.BACK, Theme.LIGHT, "Back");
		back.onPress(onBack);
		icon.setPreferredSize(new Dimension(36, 32));
		icon.setHorizontalAlignment(JLabel.CENTER);
		JPanel west = new JPanel(new BorderLayout(0, 0));
		west.setOpaque(false);
		west.add(back, BorderLayout.WEST);
		west.add(icon, BorderLayout.CENTER);
		Stack text = new Stack(1).with(name, subtitle);
		text.setBorder(new EmptyBorder(2, 0, 0, 0));
		east.setOpaque(false);
		add(west, BorderLayout.WEST);
		add(text, BorderLayout.CENTER);
		add(east, BorderLayout.EAST);
	}

	public ItemHeader trailing(JComponent... buttons)
	{
		for (JComponent b : buttons)
		{
			east.add(b);
		}
		return this;
	}

	public JLabel icon()
	{
		return icon;
	}

	public void setName(String text)
	{
		name.segs(Collections.singletonList(Seg.of(text == null ? "" : text, Theme.TEXT)));
	}

	/** @param tip what isn't plain from it, or null */
	public void setSubtitle(String text, String tip)
	{
		subtitle.setToolTipText(tip);
		subtitle.text(text == null ? "" : text);
	}

	public String nameText()
	{
		return name.plainText();
	}

	public String subtitleText()
	{
		return subtitle.plainText();
	}
}
