package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.Timer;

/**
 * "Moved 1 AGS to Kept · Undo": shown after every edit instead of an "are you sure?" dialog. Disappears after
 * {@link #SHOW_MS} (the timer pauses while the pointer is over it); the change stays revertible from the item's history
 * (W2 decision list). The message wraps instead of cutting off: the profit change it reports is the part that matters.
 * Undo keeps a fixed slot on the right. Hosts pin it to the bottom of their panel.
 */
public class Toast extends JPanel
{
	public static final int SHOW_MS = 10_000;

	private final WrapText message = new WrapText(Theme.small(), Theme.TEXT);
	private final FlatButton undo = FlatButton.link("Undo", null);
	private final JLabel mark = new JLabel(Glyph.CHECK.icon(12, Theme.TEXT));
	private final Timer timer;
	private Runnable undoAction;

	public Toast()
	{
		super(new BorderLayout(6, 0));
		setBackground(Theme.TOAST_BG);
		setBorder(Theme.box(Theme.TOAST_EDGE, 4, 6));
		JPanel markSlot = new JPanel(new BorderLayout());
		markSlot.setOpaque(false);
		markSlot.add(mark, BorderLayout.NORTH);
		add(markSlot, BorderLayout.WEST);
		add(message, BorderLayout.CENTER);
		JPanel undoSlot = new JPanel(new BorderLayout());
		undoSlot.setOpaque(false);
		undoSlot.add(undo, BorderLayout.NORTH);
		add(undoSlot, BorderLayout.EAST);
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
		MouseAdapter hold = new MouseAdapter()
		{
			@Override
			public void mouseEntered(MouseEvent e)
			{
				timer.stop();
			}

			@Override
			public void mouseExited(MouseEvent e)
			{
				if (isVisible() && (getMousePosition(true) == null))
				{
					timer.restart();
				}
			}
		};
		addMouseListener(hold);
		message.addMouseListener(hold);
		undo.addMouseListener(hold);
		setVisible(false);
	}

	/** Show a message; undo may be null (then no Undo link). Must run on the EDT. */
	public void show(String text, boolean ok, Runnable undoAction)
	{
		this.undoAction = undoAction;
		message.segs(java.util.Collections.singletonList(Seg.of(text == null ? "" : text, ok ? Theme.TEXT : Theme.LOSS)));
		setToolTipText(null);
		mark.setIcon(ok ? Glyph.CHECK.icon(12, Theme.TEXT) : Glyph.ALERT.icon(12, Theme.LOSS));
		undo.setVisible(undoAction != null);
		setBackground(ok ? Theme.TOAST_BG : Theme.ERROR_BG);
		setBorder(Theme.box(ok ? Theme.TOAST_EDGE : Theme.WARN_EDGE, 4, 6));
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
