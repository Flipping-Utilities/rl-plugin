package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;

/**
 * "Market details ›" / "Why? ›": a one-line toggle that shows extra detail under it. Closed by default, so screens
 * lead with one line and the rest is one click away. The chevron turns down when open.
 */
public class Disclosure extends Stack
{
	private final JLabel chevron = new JLabel(Glyph.CHEVRON_RIGHT.icon(9, Theme.LIGHT));
	private final JComponent content;
	private final JPanel head;
	private boolean open;

	public Disclosure(String title, JComponent content)
	{
		super(2);
		this.content = content;
		head = Ui.row(Txt.small(title, Theme.LIGHT), null, null, 4);
		JPanel chevronSlot = new JPanel(new BorderLayout());
		chevronSlot.setOpaque(false);
		chevronSlot.setBorder(new EmptyBorder(0, 0, 0, 2));
		chevronSlot.add(chevron, BorderLayout.CENTER);
		head.add(chevronSlot, BorderLayout.EAST);
		head.setBorder(new EmptyBorder(2, 0, 2, 0));
		Ui.clickable(head, null, this::toggle);
		head.setToolTipText(null);
		add(head);
		add(content);
		content.setVisible(false);
	}

	public void toggle()
	{
		setOpen(!open);
	}

	public void setOpen(boolean open)
	{
		this.open = open;
		content.setVisible(open);
		chevron.setIcon((open ? Glyph.CHEVRON_DOWN : Glyph.CHEVRON_RIGHT).icon(9, Theme.LIGHT));
		revalidate();
		repaint();
	}

	public boolean isOpen()
	{
		return open;
	}
}
