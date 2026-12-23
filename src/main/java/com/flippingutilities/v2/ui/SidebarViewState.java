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
	private Integer lastHours;
	private String profitSort = ProfitSort.BIGGEST.name();
	private boolean byRecipe;

	/** Watchlist rows expanded in place. */
	private Set<Integer> expandedWatch = new LinkedHashSet<>();
	private String watchSort = WatchOrder.Sort.RECENT.name();
	/** The two parts of the watchlist, folded. */
	private boolean starredFolded;
	private boolean recentFolded;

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
		if (kind == Period.Kind.LAST_HOURS)
		{
			return lastHours == null ? Period.THIS_WEEK : Period.lastHours(lastHours);
		}
		if (kind == Period.Kind.SPAN)
		{
			// an hour isn't worth coming back to
			return Period.THIS_WEEK;
		}
		return Period.of(kind);
	}

	public void period(Period p)
	{
		period = p.getKind().name();
		customFrom = p.getFrom() == null ? null : p.getFrom().toString();
		customTo = p.getTo() == null ? null : p.getTo().toString();
		lastHours = p.getHours();
	}

	public Period itemPeriod()
	{
		Period.Kind kind = parse(Period.Kind.class, itemPeriod, Period.Kind.LAST_30D);
		return kind == Period.Kind.CUSTOM || kind == Period.Kind.LAST_HOURS || kind == Period.Kind.SPAN ? Period.LAST_30D : Period.of(kind);
	}

	public ProfitSort profitSort()
	{
		return parse(ProfitSort.class, profitSort, ProfitSort.BIGGEST);
	}

	WatchOrder.Sort watchSort()
	{
		return parse(WatchOrder.Sort.class, watchSort, WatchOrder.Sort.RECENT);
	}

	public MoveTarget holdingsType()
	{
		return parse(MoveTarget.class, holdingsType, null);
	}

	public HistoryKind historyFilter()
	{
		return parse(HistoryKind.class, historyFilter, null);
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
