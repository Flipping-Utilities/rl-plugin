package com.flippingutilities.v2.ui.geimport;

import com.flippingutilities.v2.ui.Nav;
import com.flippingutilities.v2.ui.Screen;
import com.flippingutilities.v2.ui.SidebarController;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.GeImportSource;
import com.flippingutilities.v2.ui.model.GeImportSource.Row;
import com.flippingutilities.v2.ui.model.GeImportSource.Snapshot;
import java.awt.BorderLayout;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import javax.swing.JCheckBox;
import javax.swing.border.EmptyBorder;

/**
 * The GE history tab's untracked trades (2.0's port of the 1.x GE history panel): opens when the in-game GE history
 * is opened, lists its entries with the ones 2.0 has already recorded greyed out, and adds the ticked untracked ones
 * to the account's trades (source "import"). The match is a multiset match on item, side, quantity and price, run
 * again right before writing, so adding twice adds nothing.
 */
public class GeImportScreen extends Screen
{
	private final BackHeader header;
	private final WrapText intro = WrapText.small("Trades made while the plugin wasn't running are missing from your "
		+ "history. Tick the ones to add; they count as completed trades.", Theme.LIGHT);
	private static final String OPEN_IT = "Open the Grand Exchange history in game to see its trades here.";
	private final WrapText status = WrapText.small(OPEN_IT, Theme.DIM);
	private final Stack untracked = new Stack(2);
	private final SectionHeader trackedHeader = new SectionHeader("Already tracked");
	private final Stack tracked = new Stack(2);
	private final FlatButton add = FlatButton.primary("Add selected", this::importSelected);
	private Snapshot shown;
	private boolean bound;
	/** Ticked row indexes. Changed on the EDT only. */
	private final Set<Integer> selected = new LinkedHashSet<>();

	public GeImportScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("GE history", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		body.add(intro);
		body.add(status);
		body.add(untracked);
		body.add(add);
		body.add(trackedHeader);
		body.add(tracked);
	}

	private GeImportSource source()
	{
		return ctl.sources().getGeImport();
	}

	@Override
	public void refresh()
	{
		ctl.load("geImport", () -> source().tab(), this::bind);
	}

	void bind(Snapshot s)
	{
		if (bound && Objects.equals(s, shown))
		{
			return;
		}
		boolean sameTab = shown != null && s != null && sameEntries(shown, s);
		bound = true;
		shown = s;
		untracked.removeAll();
		tracked.removeAll();
		if (!sameTab)
		{
			// a new tab: every untracked entry starts ticked, like the 1.x panel
			selected.clear();
			if (s != null)
			{
				s.getRows().stream().filter(r -> !r.isTracked()).forEach(r -> selected.add(r.getIndex()));
			}
		}
		if (s == null)
		{
			header.setRight(null);
			status.segs(Collections.singletonList(Seg.of(OPEN_IT, Theme.DIM)));
			show(false, false);
			return;
		}
		header.setRight(s.getAccountName());
		selected.removeIf(i -> i >= s.getRows().size() || s.getRows().get(i).isTracked());
		long n = s.untracked();
		String line = s.getUnavailable() != null ? s.getUnavailable()
			: n == 0 ? "Every trade in the GE history is tracked already."
			: n + " of " + s.getRows().size() + " trades aren't tracked.";
		status.segs(Collections.singletonList(Seg.of(line, s.getUnavailable() != null ? Theme.YELLOW : Theme.LIGHT)));
		for (Row r : s.getRows())
		{
			if (r.isTracked())
			{
				tracked.add(Ui.row(null, Txt.small(r.getItemName(), Theme.DIM), Txt.small(describe(r), Theme.DIM), 4));
			}
			else
			{
				untracked.add(row(r, s.getUnavailable() == null));
			}
		}
		show(n > 0, n < s.getRows().size());
		updateAdd();
	}

	/** The same tab (only the tracked marks changed): the ticks are kept. */
	private static boolean sameEntries(Snapshot a, Snapshot b)
	{
		if (a.getRows().size() != b.getRows().size() || !Objects.equals(a.getAccountName(), b.getAccountName()))
		{
			return false;
		}
		for (int i = 0; i < a.getRows().size(); i++)
		{
			Row x = a.getRows().get(i);
			Row y = b.getRows().get(i);
			if (x.getItemId() != y.getItemId() || x.isBuy() != y.isBuy() || x.getQty() != y.getQty() || x.getPriceEach() != y.getPriceEach())
			{
				return false;
			}
		}
		return true;
	}

	private JCheckBox row(Row r, boolean enabled)
	{
		JCheckBox box = Ui.check(new JCheckBox(r.getItemName() + "  " + describe(r), selected.contains(r.getIndex())));
		box.setEnabled(enabled);
		box.getAccessibleContext().setAccessibleName((r.isBuy() ? "Bought " : "Sold ") + r.getItemName() + ", " + describe(r));
		box.addActionListener(e ->
		{
			if (box.isSelected())
			{
				selected.add(r.getIndex());
			}
			else
			{
				selected.remove(r.getIndex());
			}
			updateAdd();
		});
		return box;
	}

	static String describe(Row r)
	{
		return (r.isBuy() ? "bought " : "sold ") + UiFormat.qty(r.getQty()) + " @ " + UiFormat.price(r.getPriceEach());
	}

	private void show(boolean any, boolean anyTracked)
	{
		untracked.setVisible(any);
		add.setVisible(any);
		trackedHeader.setVisible(anyTracked);
		tracked.setVisible(anyTracked);
		body.revalidate();
		body.repaint();
	}

	private void updateAdd()
	{
		int n = selected.size();
		add.setText(n == 0 ? "Add selected" : "Add " + n + " trade" + (n == 1 ? "" : "s"));
		if (shown != null && shown.getUnavailable() != null)
		{
			add.disabled(shown.getUnavailable());
		}
		else if (n == 0)
		{
			add.disabled("Tick the trades to add");
		}
		else
		{
			add.disabled(null);
		}
	}

	private void importSelected()
	{
		Set<Integer> rows = Collections.unmodifiableSet(new LinkedHashSet<>(selected));
		if (rows.isEmpty())
		{
			return;
		}
		ctl.act(() -> source().importRows(rows));
	}

	// ---- test hooks

	Snapshot shown()
	{
		return shown;
	}

	Set<Integer> selected()
	{
		return Collections.unmodifiableSet(selected);
	}

	FlatButton addButton()
	{
		return add;
	}
}
