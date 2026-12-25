package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.function.Consumer;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;

/**
 * "Moved 1 AGS to Kept · Undo": shown after every edit instead of an "are you sure?" dialog. Disappears after
 * {@link #SHOW_MS} (the timer pauses while the pointer is over it); the change stays revertible from the item's history
 * (W2 decision list). The message wraps instead of cutting off: the profit change it reports is the part that matters.
 * Undo keeps a fixed slot on the right. Hosts pin it to the bottom of their panel.
 */
public class Toast extends JPanel
{
	public static final int SHOW_MS = 10_000;
	private static final int READ_MS_PER_CHAR = 80;

	private final WrapText message = new WrapText(Theme.small(), Theme.TEXT);
	private final FlatButton undo = FlatButton.link("Undo", null);
	private final JLabel mark = new JLabel(Glyph.CHECK.icon(12, Theme.TEXT));
	private final Timer timer;
	private Runnable undoAction;
	private Consumer<Boolean> onShown = b -> { };

	public Toast()
	{
		super(new BorderLayout(6, 0));
		setBackground(Theme.TOAST_BG);
		setBorder(Theme.box(Theme.TOAST_EDGE, 1, 6));
		JPanel markSlot = new JPanel(new BorderLayout());
		markSlot.setOpaque(false);
		markSlot.add(mark, BorderLayout.NORTH);
		add(markSlot, BorderLayout.WEST);
		// the mark, the first line of the message and Undo share one line
		markSlot.setBorder(new EmptyBorder(6, 0, 0, 0));
		JPanel messageSlot = new JPanel(new BorderLayout());
		messageSlot.setOpaque(false);
		messageSlot.setBorder(new EmptyBorder(6, 0, 3, 0));
		messageSlot.add(message, BorderLayout.CENTER);
		add(messageSlot, BorderLayout.CENTER);
		JPanel undoSlot = new JPanel(new BorderLayout());
		undoSlot.setOpaque(false);
		undoSlot.add(undo, BorderLayout.NORTH);
		add(undoSlot, BorderLayout.EAST);
		undo.setPreferredSize(new Dimension(undo.getPreferredSize().width, 24));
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

	/** Told when the toast appears and goes, so the host can make room for it. */
	public void onShown(Consumer<Boolean> onShown)
	{
		this.onShown = onShown;
	}

	/** Why something was refused, and what to do about it, can take seven lines. */
	static int showMs(String text)
	{
		return Math.max(SHOW_MS, text == null ? 0 : READ_MS_PER_CHAR * text.length());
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
		setBorder(Theme.box(ok ? Theme.TOAST_EDGE : Theme.WARN_EDGE, 1, 6));
		setVisible(true);
		onShown.accept(true);
		timer.setInitialDelay(showMs(text));
		timer.restart();
		revalidate();
		repaint();
	}

	public void hideToast()
	{
		timer.stop();
		undoAction = null;
		setVisible(false);
		onShown.accept(false);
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
