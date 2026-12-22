package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitSort;
import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.Data;

/**
 * What the sidebar remembers across rebuilds, tab switches and restarts (UX 3.5: rows keep their expanded / period /
 * page state). Persisted as one small JSON string in the plugin config. Unknown or broken JSON falls back to
 * defaults; fields are plain types so old saved states keep loading.
 */
@Data
public class SidebarViewState
{
	public static final String TAB_TRADE = "trade";
	public static final String TAB_PROFIT = "profit";
	/** Bumped when the What's new card has new content. */
	public static final String WHATS_NEW_VERSION = "2.0";

	private String tab = TAB_TRADE;
	/** Selected account hash; null with {@link #allAccounts} false means "follow the logged-in account". */
	private String accountId;
	private boolean allAccounts;

	private String period = Period.Kind.THIS_WEEK.name();
	private String customFrom;
	private String customTo;
	private String profitSort = ProfitSort.PROFIT.name();
	private boolean byRecipe;

	/** Watchlist rows expanded in place. */
	private Set<Integer> expandedWatch = new LinkedHashSet<>();
	/**
	 * Starred items (every account): always on the watchlist, and found by the GE search under their code. Moved here
	 * from 1.x's per-item favourites (seeded once from the 1.x files: {@link #starsSeeded}). Concurrent: the star
	 * action writes it on the sidebar worker, the EDT and the client thread (GE search) read it.
	 */
	private Set<Integer> starred = ConcurrentHashMap.newKeySet();
	/** GE search code per starred item (typing it in the GE search lists the items with that code); "1" when absent. */
	private Map<Integer, String> starCodes = new ConcurrentHashMap<>();
	/** The 1.x favourites were copied into {@link #starred} (done once). */
	private boolean starsSeeded;

	private String holdingsType;
	private boolean longHeldOnly;
	private String historyFilter;
	private String itemPeriod = Period.Kind.LAST_30D.name();

	private String whatsNewSeen;
	/** The slot-shape legend above Slots was dismissed (it explains the glyphs until then). */
	private boolean slotLegendSeen;

	/**
	 * "Hide history before…" per account id (epoch ms): a view filter, nothing is deleted. Concurrent: the edit writes it
	 * on the sidebar worker while loads read it on the read threads and the EDT.
	 */
	private java.util.Map<String, Long> hiddenBefore = new ConcurrentHashMap<>();

	public Period period()
	{
		Period.Kind kind = parse(Period.Kind.class, period, Period.Kind.THIS_WEEK);
		if (kind == Period.Kind.CUSTOM)
		{
			try
			{
				return Period.custom(LocalDate.parse(customFrom), LocalDate.parse(customTo));
			}
			catch (RuntimeException e)
			{
				return Period.THIS_WEEK;
			}
		}
		return Period.of(kind);
	}

	public void period(Period p)
	{
		period = p.getKind().name();
		customFrom = p.getFrom() == null ? null : p.getFrom().toString();
		customTo = p.getTo() == null ? null : p.getTo().toString();
	}

	public Period itemPeriod()
	{
		Period.Kind kind = parse(Period.Kind.class, itemPeriod, Period.Kind.LAST_30D);
		return kind == Period.Kind.CUSTOM ? Period.LAST_30D : Period.of(kind);
	}

	public ProfitSort profitSort()
	{
		return parse(ProfitSort.class, profitSort, ProfitSort.PROFIT);
	}

	public MoveTarget holdingsType()
	{
		return parse(MoveTarget.class, holdingsType, null);
	}

	public HistoryKind historyFilter()
	{
		return parse(HistoryKind.class, historyFilter, null);
	}

	/** The GE search code of starred items when none was set. */
	public static final String DEFAULT_STAR_CODE = "1";

	public void setStarred(Set<Integer> starred)
	{
		Set<Integer> out = ConcurrentHashMap.newKeySet();
		if (starred != null)
		{
			starred.stream().filter(java.util.Objects::nonNull).forEach(out::add);
		}
		this.starred = out;
	}

	public void setStarCodes(Map<Integer, String> codes)
	{
		Map<Integer, String> out = new ConcurrentHashMap<>();
		if (codes != null)
		{
			codes.forEach((k, v) ->
			{
				if (k != null && v != null)
				{
					out.put(k, v);
				}
			});
		}
		this.starCodes = out;
	}

	/** Stars or unstars an item; its GE search code is kept for a later star. */
	public void star(int itemId, boolean on)
	{
		if (on)
		{
			starred.add(itemId);
		}
		else
		{
			starred.remove(itemId);
		}
	}

	/** The starred items whose GE search code is {@code code}. Any thread. */
	public Set<Integer> starredWithCode(String code)
	{
		Set<Integer> out = new LinkedHashSet<>();
		if (code == null)
		{
			return out;
		}
		for (Integer id : starred)
		{
			if (code.equals(starCodes.getOrDefault(id, DEFAULT_STAR_CODE)))
			{
				out.add(id);
			}
		}
		return out;
	}

	/**
	 * Copies the 1.x favourites (item id → GE search code) into the stars, once: later calls change nothing.
	 *
	 * @return true when this call seeded them
	 */
	public synchronized boolean seedStars(Map<Integer, String> favourites)
	{
		if (starsSeeded || favourites == null)
		{
			// null: the 1.x favourites couldn't be read; not marked done, so the seed is tried again
			return false;
		}
		if (favourites != null)
		{
			favourites.forEach((id, code) ->
			{
				if (id != null)
				{
					starred.add(id);
					if (code != null && !DEFAULT_STAR_CODE.equals(code))
					{
						starCodes.putIfAbsent(id, code);
					}
				}
			});
		}
		starsSeeded = true;
		return true;
	}

	public void setHiddenBefore(Map<String, Long> hiddenBefore)
	{
		this.hiddenBefore = concurrent(hiddenBefore);
	}

	/** A thread-safe copy; null keys or values (hand-edited JSON) are left out, a ConcurrentHashMap can't hold them. */
	private static Map<String, Long> concurrent(Map<String, Long> m)
	{
		Map<String, Long> out = new ConcurrentHashMap<>();
		if (m != null)
		{
			m.forEach((k, v) ->
			{
				if (k != null && v != null)
				{
					out.put(k, v);
				}
			});
		}
		return out;
	}

	public boolean toggleExpanded(int itemId)
	{
		if (!expandedWatch.remove(itemId))
		{
			expandedWatch.add(itemId);
			return true;
		}
		return false;
	}

	public String toJson(Gson gson)
	{
		return gson.toJson(this);
	}

	public static SidebarViewState fromJson(Gson gson, String json)
	{
		if (json == null || json.trim().isEmpty())
		{
			return new SidebarViewState();
		}
		try
		{
			SidebarViewState s = gson.fromJson(json, SidebarViewState.class);
			if (s == null)
			{
				return new SidebarViewState();
			}
			if (s.expandedWatch == null)
			{
				s.expandedWatch = new LinkedHashSet<>();
			}
			// Gson fills these with its own (not thread-safe) types
			s.setStarred(s.starred);
			s.setStarCodes(s.starCodes);
			// Gson fills the field with its own map type
			s.hiddenBefore = concurrent(s.hiddenBefore);
			if (!TAB_PROFIT.equals(s.tab))
			{
				s.tab = TAB_TRADE;
			}
			return s;
		}
		catch (JsonSyntaxException | IllegalStateException e)
		{
			return new SidebarViewState();
		}
	}

	private static <E extends Enum<E>> E parse(Class<E> type, String name, E fallback)
	{
		if (name == null)
		{
			return fallback;
		}
		try
		{
			return Enum.valueOf(type, name);
		}
		catch (IllegalArgumentException e)
		{
			return fallback;
		}
	}
}
