package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.Collections;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;

/**
 * The one item header (2.0 item page and the item lookup): painted back chevron, 36 x 32 sprite, the name in the
 * RuneScape font wrapping onto a second line instead of cutting off, and a dim subtitle ("limit 3/8 · resets 2h14").
 * An optional trailing control (the "more" menu) sits on the right.
 */
public class ItemHeader extends JPanel
{
	private final JLabel back = new JLabel(Glyph.BACK.icon(14, Theme.LIGHT));
	private final JLabel icon = new JLabel();
	private final WrapText name = new WrapText(Theme.regular(), Theme.TEXT).lineGap(1);
	private final Txt subtitle = Txt.small("", Theme.DIM);
	private final JPanel east = new JPanel(new BorderLayout());

	public ItemHeader(Runnable onBack)
	{
		super(new BorderLayout(3, 0));
		setOpaque(false);
		setBorder(new EmptyBorder(4, Theme.PAD - 2, 2, Theme.PAD));
		back.setToolTipText("Back");
		back.setPreferredSize(new Dimension(16, 30));
		back.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		back.setVisible(onBack != null);
		back.addMouseListener(new MouseAdapter()
		{
			@Override
			public void mouseReleased(MouseEvent e)
			{
				if (onBack != null)
				{
					onBack.run();
				}
			}
		});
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

	public ItemHeader trailing(JComponent c)
	{
		east.removeAll();
		east.add(c, BorderLayout.NORTH);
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

	public void setSubtitle(String text)
	{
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
