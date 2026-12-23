package com.flippingutilities.v2.ui.components;

import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.function.Consumer;
import javax.swing.JCheckBox;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;

/** A switch and, under its name, what it does. A click on the words switches it too. */
public final class CheckRow extends Stack
{
	private static final int INDENT = 18;

	private final JCheckBox box;
	private final WrapText what;

	public CheckRow(String name, String what, Consumer<Boolean> onChange)
	{
		super(0);
		box = Ui.check(new JCheckBox(name));
		box.setForeground(Theme.TEXT);
		box.setBorder(new EmptyBorder(3, 0, 2, 0));
		box.getAccessibleContext().setAccessibleDescription(what);
		box.addActionListener(e -> onChange.accept(box.isSelected()));
		this.what = WrapText.small(what, Theme.LIGHT);
		JPanel words = Ui.row(null, this.what, null, 0);
		words.setBorder(new EmptyBorder(0, INDENT, 3, 0));
		words.addMouseListener(new MouseAdapter()
		{
			@Override
			public void mouseReleased(MouseEvent e)
			{
				if (words.contains(e.getPoint()) && e.getButton() == MouseEvent.BUTTON1)
				{
					box.doClick();
				}
			}
		});
		add(box);
		add(words);
	}

	/** Doesn't call back. */
	public void set(boolean on)
	{
		box.setSelected(on);
	}

	public JCheckBox box()
	{
		return box;
	}

	public String what()
	{
		return what.plainText();
	}
}
