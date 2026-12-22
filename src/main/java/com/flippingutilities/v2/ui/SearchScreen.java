package com.flippingutilities.v2.ui;

import com.flippingutilities.itemview.ItemRef;
import com.flippingutilities.v2.ui.components.ItemRow;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.SearchHit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Results of the always-visible "Search any item…" field: your items first (what you hold, what you made on them),
 * then any GE item. Enter opens the first hit. Rows are reconciled by item id, so typing doesn't flicker.
 */
public class SearchScreen extends Screen
{
	static final int MAX_MINE = 6;
	static final int MAX_ALL = 25;

	private final SectionHeader mineHeader = new SectionHeader("Your items");
	private final Stack mine = new Stack(2);
	private final SectionHeader allHeader = new SectionHeader("All GE items");
	private final Stack all = new Stack(2);
	private final WrapText empty = WrapText.small("", Theme.DIM);
	private final KeyedList<Integer, SearchHit, ItemRow> mineRows;
	private final KeyedList<Integer, SearchHit, ItemRow> allRows;
	private String query = "";
	private List<SearchHit> hits = Collections.emptyList();

	public SearchScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		body.add(mineHeader);
		body.add(mine);
		body.add(allHeader);
		body.add(all);
		body.add(empty);
		mineRows = new KeyedList<>(mine, SearchHit::getItemId, h -> row(), this::bindRow);
		allRows = new KeyedList<>(all, SearchHit::getItemId, h -> row(), this::bindRow);
	}

	private ItemRow row()
	{
		return new ItemRow(ctl.sources().getIcons()).height(28);
	}

	private void bindRow(ItemRow r, SearchHit h)
	{
		r.setItem(h.getItemId());
		r.setName(Collections.singletonList(Seg.of(h.getName(), Theme.TEXT)));
		List<Seg> sub = new ArrayList<>();
		if (h.isMine())
		{
			if (h.getHeld() > 0)
			{
				sub.add(Seg.of("held " + UiFormat.qty(h.getHeld()), Theme.LIGHT));
			}
			if (h.getProfit() != null)
			{
				if (!sub.isEmpty())
				{
					sub.add(Seg.of(UiFormat.DOT, Theme.DIM));
				}
				sub.add(Seg.of("your profit ", Theme.LIGHT));
				sub.add(Seg.of(UiFormat.signedGp(h.getProfit()), Theme.profit(h.getProfit())));
			}
		}
		r.setSub(sub);
		r.onClick(() -> nav.openItem(h.getItemId(), h.getName()));
	}

	public void setQuery(String q)
	{
		query = q == null ? "" : q.trim();
		refresh();
	}

	@Override
	public void refresh()
	{
		String q = query;
		if (q.isEmpty())
		{
			bind(q, Collections.emptyList());
			return;
		}
		ctl.load("search", () -> search(q), r -> bind(q, r));
	}

	private List<SearchHit> search(String q)
	{
		List<SearchHit> out = new ArrayList<>(ctl.sources().getLedger().searchMine(ctl.scope(), q, MAX_MINE));
		Set<Integer> seen = new HashSet<>();
		out.forEach(h -> seen.add(h.getItemId()));
		if (ctl.sources().getCatalog() != null)
		{
			for (ItemRef ref : ctl.sources().getCatalog().search(q, MAX_ALL))
			{
				if (seen.add(ref.getId()))
				{
					out.add(new SearchHit(ref.getId(), ref.getName(), false, 0, null));
				}
			}
		}
		return out;
	}

	void bind(String q, List<SearchHit> results)
	{
		if (!q.equals(query))
		{
			return; // a newer query is on its way
		}
		hits = results;
		List<SearchHit> m = new ArrayList<>();
		List<SearchHit> a = new ArrayList<>();
		for (SearchHit h : results)
		{
			(h.isMine() ? m : a).add(h);
		}
		mineRows.update(m);
		allRows.update(a);
		mineHeader.setVisible(!m.isEmpty());
		mine.setVisible(!m.isEmpty());
		allHeader.setVisible(!a.isEmpty());
		all.setVisible(!a.isEmpty());
		empty.setVisible(results.isEmpty());
		empty.rich(q.isEmpty() ? "Type an item name. Your items come first, then every GE item."
			: "No tradeable item matches \"" + q + "\". Part of a name is enough, like \"whip\".");
		body.revalidate();
		body.repaint();
	}

	/** Enter in the search field: open the best hit. */
	public boolean openFirst()
	{
		if (hits.isEmpty())
		{
			return false;
		}
		nav.openItem(hits.get(0).getItemId(), hits.get(0).getName());
		return true;
	}

	List<SearchHit> hits()
	{
		return hits;
	}
}
