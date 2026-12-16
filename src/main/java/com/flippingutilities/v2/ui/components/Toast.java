package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.Timer;

/**
 * "Moved 1 AGS to Kept · Undo": shown after every edit instead of an "are you sure?" dialog. Disappears after
 * {@link #SHOW_MS}; the change stays revertible from the item's history (W2 decision list).
 */
public class Toast extends JPanel
{
	public static final int SHOW_MS = 10_000;

	private final Txt message = Txt.small("", Theme.TEXT);
	private final FlatButton undo = FlatButton.link("Undo", null);
	private final JLabel mark = new JLabel(Glyph.CHECK.icon(12, Theme.GREEN));
	private final Timer timer;
	private Runnable undoAction;

	public Toast()
	{
		super(new BorderLayout(6, 0));
		setBackground(Theme.TOAST_BG);
		setBorder(Theme.box(Theme.TOAST_EDGE, 4, 6));
		add(mark, BorderLayout.WEST);
		add(message, BorderLayout.CENTER);
		add(undo, BorderLayout.EAST);
		undo.onClick(() ->
		{
			Runnable a = undoAction;
			hideToast();
			if (a != null)
			{
				a.run();
			}
		});
		timer = new Timer(SHOW_MS, e -> hideToast());
		timer.setRepeats(false);
		setVisible(false);
	}

	/** Show a message; undo may be null (then no Undo link). Must run on the EDT. */
	public void show(String text, boolean ok, Runnable undoAction)
	{
		this.undoAction = undoAction;
		message.text(text, ok ? Theme.TEXT : Theme.RED);
		mark.setIcon(ok ? Glyph.CHECK.icon(12, Theme.GREEN) : Glyph.ALERT.icon(12, Theme.RED));
		undo.setVisible(undoAction != null);
		setBackground(ok ? Theme.TOAST_BG : Theme.FIX_BG);
		setBorder(Theme.box(ok ? Theme.TOAST_EDGE : Theme.FIX_EDGE, 4, 6));
		setVisible(true);
		timer.restart();
		revalidate();
		repaint();
	}

	public void hideToast()
	{
		timer.stop();
		undoAction = null;
		setVisible(false);
		if (getParent() != null)
		{
			getParent().repaint();
		}
	}

	public String text()
	{
		return message.plainText();
	}

	public FlatButton undoButton()
	{
		return undo;
	}
}
