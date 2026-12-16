package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;

/** "‹ Holdings            38 items": the header of every drill-in view. The chevron (or the title) goes back. */
public class BackHeader extends JPanel
{
	private final Txt title = Txt.regular("", Theme.TEXT);
	private final Txt right = Txt.small("", Theme.DIM).right();

	public BackHeader(String text, Runnable onBack)
	{
		super(new BorderLayout(4, 0));
		setOpaque(false);
		setBorder(new EmptyBorder(2, 0, 2, 0));
		JLabel back = new JLabel(Glyph.BACK.icon(14, Theme.LIGHT));
		back.setPreferredSize(new Dimension(18, 22));
		back.setToolTipText("Back");
		back.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		MouseAdapter goBack = new MouseAdapter()
		{
			@Override
			public void mouseReleased(MouseEvent e)
			{
				onBack.run();
			}
		};
		back.addMouseListener(goBack);
		title.text(text);
		add(back, BorderLayout.WEST);
		add(title, BorderLayout.CENTER);
		add(right, BorderLayout.EAST);
	}

	public void setTitle(String text)
	{
		title.text(text);
	}

	public void setRight(String text)
	{
		right.text(text == null ? "" : text);
	}

	public String text()
	{
		return title.plainText() + " " + right.plainText();
	}
}
