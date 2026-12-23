package com.flippingutilities.v2.ui;

import com.flippingutilities.itemview.ItemMatch;
import com.flippingutilities.itemview.ItemRef;
import com.flippingutilities.v2.ui.components.ItemLine;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.SearchHit;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * What the search field finds, best first, with the items the player traded before the others. The keyboard stays in the
 * field: up and down choose a row, Enter opens it.
 */
public class SearchScreen extends Screen
{
	/** Enough to scroll a little; a longer list is searched faster by typing one more letter. */
	static final int MAX = 30;
	/** Traded items put before better known ones; the others stay where they are. */
	private static final int MINE_FIRST = 8;

	private final Stack list = new Stack(1);
	private final KeyedList<Integer, SearchHit, ItemLine> rows;
	private final WrapText none = WrapText.small("", Theme.DETAIL);
	private String query = "";
	/** The query the rows are for. */
	private String shown = "";
	private List<SearchHit> hits = Collections.emptyList();
	/** The row Enter opens. */
	private int chosen;
	/** Enter was pressed before the answer to what was typed came. */
	private boolean openNext;

	public SearchScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		body.with(none, list);
		none.setVisible(false);
		rows = new KeyedList<>(list, SearchHit::getItemId, h -> new ItemLine(ctl.sources().getIcons()), this::bindRow);
	}

	private void bindRow(ItemLine line, SearchHit h)
	{
		boolean on = hits.indexOf(h) == chosen;
		String held = h.getHeld() > 0 ? "held " + UiFormat.qty(h.getHeld()) : "";
		List<Seg> words = new ArrayList<>();
		if (h.isMine())
		{
			words.add(Seg.of(!held.isEmpty() ? held : h.getProfit() == null ? "traded" : "", Theme.DETAIL));
			if (h.getProfit() != null)
			{
				words.add(Seg.of((held.isEmpty() ? "" : ", ") + (h.getProfit() < 0 ? "lost " : "made "), Theme.DETAIL));
				words.add(Seg.of(UiFormat.gp(Math.abs(h.getProfit())), Theme.profit(h.getProfit())));
			}
		}
		String spoken = words.stream().map(Seg::getText).collect(Collectors.joining());
		int end = line.breakOf(h.getName());
		if (end < h.getName().length())
		{
			String rest = h.getName().substring(end).trim();
			words.add(0, Seg.of(rest + (spoken.isEmpty() ? "" : ", "), Theme.TEXT));
			spoken = rest + (spoken.isEmpty() ? "" : ", ") + spoken;
		}
		line.set(ItemLine.Model.builder().itemId(h.getItemId()).name(h.getName().substring(0, end)).words(words).tip(h.getName()).on(on)
			.spoken(spoken + (on ? ", Enter opens it" : "")).build());
		line.onPress(() -> nav.openItem(h.getItemId(), h.getName()));
	}

	public void setQuery(String q)
	{
		query = q == null ? "" : q.trim();
		openNext = false;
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
		load("search", () -> search(q), r -> bind(q, r));
	}

	@Override
	protected void loadFailed(String key)
	{
		// the rows are of what was typed before
		openNext = false;
		shown = "";
		hits = Collections.emptyList();
		rows.update(hits);
		none.setVisible(false);
	}

	private List<SearchHit> search(String q)
	{
		Map<Integer, SearchHit> mine = new LinkedHashMap<>();
		ctl.sources().getLedger().traded(ctl.scope()).forEach(h -> mine.put(h.getItemId(), h));
		return rank(q, ctl.sources().getCatalog() == null ? Collections.emptyList() : ctl.sources().getCatalog().search(q, Integer.MAX_VALUE),
			mine);
	}

	/**
	 * What was typed in full or by its nickname, then traded items it begins a word of, then the others it does, then those it
	 * is only inside of.
	 *
	 * @param found the catalog's answer, best first
	 */
	static List<SearchHit> rank(String q, List<ItemRef> found, Map<Integer, SearchHit> mine)
	{
		ItemMatch match = new ItemMatch(q);
		Map<Integer, SearchHit> all = new LinkedHashMap<>();
		for (ItemRef r : found)
		{
			all.put(r.getId(), mine.getOrDefault(r.getId(), new SearchHit(r.getId(), r.getName(), false, 0, null)));
		}
		// traded, but not in today's list of the Grand Exchange
		mine.values().stream().filter(h -> !all.containsKey(h.getItemId()) && match.of(h.getName(), 0) != null)
			.sorted(Comparator.comparing(SearchHit::getName)).collect(Collectors.toList()).forEach(h -> all.put(h.getItemId(), h));
		Map<SearchHit, Integer> group = new LinkedHashMap<>();
		int first = 0;
		for (SearchHit h : all.values())
		{
			ItemMatch.Fit f = match.of(h.getName(), 0);
			boolean inside = f == null || f.getTier() == ItemMatch.Tier.INSIDE;
			boolean exact = String.valueOf(h.getItemId()).equals(q) || f != null && f.getTier().compareTo(ItemMatch.Tier.NICKNAME) <= 0;
			// one letter begins a word of nearly everything
			boolean begins = q.length() > 2 || h.getName().regionMatches(true, 0, q, 0, q.length());
			boolean ahead = h.isMine() && !exact && begins && first < MINE_FIRST;
			first += ahead ? 1 : 0;
			group.put(h, exact ? 0 : inside ? ahead ? 3 : 4 : ahead ? 1 : 2);
		}
		return group.entrySet().stream().sorted(Map.Entry.comparingByValue()).limit(MAX).map(Map.Entry::getKey).collect(Collectors.toList());
	}

	void bind(String q, List<SearchHit> results)
	{
		if (!q.equals(query))
		{
			return; // a newer query is on its way
		}
		if (q.equals(shown) && chosen > 0 && chosen < hits.size())
		{
			// newer figures of the same rows: what was chosen stays chosen
			int id = hits.get(chosen).getItemId();
			int at = results.stream().map(SearchHit::getItemId).collect(Collectors.toList()).indexOf(id);
			chosen = Math.max(0, at);
		}
		else
		{
			chosen = 0;
		}
		if (!q.equals(shown))
		{
			scrollTop();
		}
		shown = q;
		hits = results;
		rows.update(results);
		// a spelling mistake finds what it is closest to
		boolean close = !results.isEmpty() && new ItemMatch(q).of(results.get(0).getName(), 0) == null
			&& !q.equals(String.valueOf(results.get(0).getItemId()));
		none.setVisible(close || results.isEmpty() && !q.isEmpty());
		none.rich("Nothing is called \"" + q + "\"." + (close ? " Closest:" : ""));
		body.revalidate();
		body.repaint();
		if (openNext)
		{
			openFirst();
		}
	}

	/** Up and down in the search field. */
	void move(int by)
	{
		int to = Math.max(0, Math.min(hits.size() - 1, chosen + by));
		if (hits.isEmpty() || to == chosen)
		{
			return;
		}
		chosen = to;
		rows.update(hits);
		ItemLine line = rows.get(hits.get(to).getItemId());
		line.scrollRectToVisible(new Rectangle(0, 0, line.getWidth(), line.getHeight()));
	}

	/** Enter in the search field: opens the chosen row, or the best one of what is still being looked for. */
	public boolean openFirst()
	{
		openNext = !shown.equals(query);
		if (openNext || hits.isEmpty())
		{
			return false;
		}
		SearchHit h = hits.get(chosen);
		nav.openItem(h.getItemId(), h.getName());
		return true;
	}

	List<SearchHit> hits()
	{
		return hits;
	}

	int chosen()
	{
		return chosen;
	}
}
