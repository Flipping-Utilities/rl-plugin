package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Ui;
import java.awt.BorderLayout;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.border.EmptyBorder;

/**
 * A sidebar view: an optional fixed header and a scrolling body of stacked blocks. Components are created once and
 * updated in place by {@link #refresh()}, so a refresh keeps the scroll position, expanded rows and focus.
 */
public abstract class Screen extends JPanel
{
	protected final SidebarController ctl;
	protected final Nav nav;
	protected final Stack body = new Stack(Theme.GAP);
	protected final JScrollPane scroll;

	protected Screen(SidebarController ctl, Nav nav)
	{
		super(new BorderLayout());
		this.ctl = ctl;
		this.nav = nav;
		setBackground(Theme.BG);
		body.setBorder(new EmptyBorder(4, Theme.PAD, 8, Theme.PAD));
		scroll = Ui.scroll(body);
		add(scroll, BorderLayout.CENTER);
	}

	/** Reload this view's data (off the EDT) and bind it. Must be called on the EDT. */
	public abstract void refresh();

	/** A toast takes the place of what a tab pins to its bottom, so the lists above keep their height. */
	void toastShown(boolean shown)
	{
	}

	/** A long action started or ended ({@link SidebarController#busy}). */
	void busyChanged()
	{
	}

	/** Scroll back to the top (when opening a different item, not on refresh). */
	protected void scrollTop()
	{
		scroll.getVerticalScrollBar().setValue(0);
	}
}
