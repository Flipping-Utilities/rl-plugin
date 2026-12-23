package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.Notice;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Ui;
import java.awt.BorderLayout;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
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
	/** Above the page while something of it can't be read: never a blank page without a word. */
	private final Notice trouble = new Notice();
	/** The loads whose last answer was a failure. */
	private final Set<String> failing = new HashSet<>();

	protected Screen(SidebarController ctl, Nav nav)
	{
		super(new BorderLayout());
		this.ctl = ctl;
		this.nav = nav;
		setBackground(Theme.BG);
		body.setBorder(new EmptyBorder(4, Theme.PAD, 8, Theme.PAD));
		trouble.setBorder(new EmptyBorder(6, Theme.PAD, 2, Theme.PAD));
		scroll = Ui.scroll(new Stack(0).with(trouble, body));
		add(scroll, BorderLayout.CENTER);
	}

	/** Reload this view's data (off the EDT) and bind it. Must be called on the EDT. */
	public abstract void refresh();

	/** {@link SidebarController#load} for this page: a load that fails is said at its top until it works again. */
	protected final <T> void load(String key, Supplier<T> work, Consumer<T> apply)
	{
		ctl.load(key, work, r ->
		{
			apply.accept(r);
			failing.remove(key);
			showTrouble();
		}, () ->
		{
			failing.add(key);
			showTrouble();
			loadFailed(key);
		});
	}

	private void showTrouble()
	{
		trouble.set(Glyph.ALERT, Theme.WARN, failing.isEmpty() ? null : SidebarController.NOT_READ);
	}

	/** What the page said until now is still there: a page whose rows belong to an older question clears them. */
	protected void loadFailed(String key)
	{
	}

	/** What is wrong with this page, null when it could be read. */
	String trouble()
	{
		return trouble.text();
	}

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
