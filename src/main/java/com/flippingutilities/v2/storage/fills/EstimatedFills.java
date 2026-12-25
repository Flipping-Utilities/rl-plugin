package com.flippingutilities.v2.storage.fills;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.storage.v1.V1Mapping;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * What an order cost as far as 1.x saw it is an average, rounded down ({@link V1Mapping#EST}). The GE says what it really cost, as long
 * as the order is in its slot. Then the estimated fill gets the exact price, once: the same record with another {@code sp} and without
 * the mark takes its place, here and on the site (docs/v2/sync.md, "Estimated prices"). Only an estimate is ever changed.
 */
public final class EstimatedFills
{
	private EstimatedFills()
	{
	}

	public static boolean isEstimate(FillRecord f)
	{
		return V1Mapping.isEstimate(f.getExtra());
	}

	/** Whether {@code exact} is {@code estimate} with its price put right, and nothing else changed (as the site compares them, push.ts). */
	public static boolean corrects(FillRecord estimate, FillRecord exact)
	{
		return isEstimate(estimate) && !isEstimate(exact) && sameButPrice(estimate, exact);
	}

	/**
	 * Whether a price the site has stands instead of {@code own}, for the same units: an exact one replaces an estimate, and another
	 * exact one, when two PCs put it right from different sights of the order (the first on the site stands). Never an estimate.
	 */
	public static boolean stands(FillRecord site, FillRecord own)
	{
		return own.getQuality() == Quality.LEGACY && !isEstimate(site) && site.getSpent() != own.getSpent() && sameButPrice(own, site);
	}

	private static boolean sameButPrice(FillRecord a, FillRecord b)
	{
		return bare(a).equals(bare(b)) && json(exact(a.getExtra())).equals(json(exact(b.getExtra())));
	}

	/** (A line in a journal names no account, and the site keeps the extra keys in another order.) */
	private static FillRecord bare(FillRecord f)
	{
		return f.toBuilder().account(null).spent(0).extra(null).build();
	}

	private static JsonObject json(String extra)
	{
		return extra == null ? new JsonObject() : new JsonParser().parse(extra).getAsJsonObject();
	}

	/** One of these can be a correction in a client's inbox: a client records nothing else of this quality. */
	public static boolean isCorrection(FillRecord recorded)
	{
		return recorded.getQuality() == Quality.LEGACY && !isEstimate(recorded);
	}

	/**
	 * The fills to put right when the GE shows {@code now}, which is surely the order these are all the fills of. None in doubt:
	 * <ul>
	 * <li>The same units for another total: the estimates take the difference, when rounding explains it. That is less than 1 gp each for
	 * what 1.x saw at once, and less than 2 for an order imported in parts.</li>
	 * <li>More units, but less than 1 gp each left for them: the estimates are too high. What the exact fills leave goes to the estimated
	 * and the new units, by the unit.</li>
	 * <li>More units with a price of their own: nothing. The fill that comes takes the rest, and the total is right.</li>
	 * </ul>
	 */
	static List<FillRecord> corrected(Collection<FillRecord> fills, TradeRecord now)
	{
		List<FillRecord> estimates = fills.stream().filter(EstimatedFills::isEstimate).collect(Collectors.toList());
		long units = fills.stream().mapToLong(FillRecord::getQty).sum(), cost = fills.stream().mapToLong(FillRecord::getSpent).sum();
		long estimatedUnits = estimates.stream().mapToLong(FillRecord::getQty).sum();
		long estimated = estimates.stream().mapToLong(FillRecord::getSpent).sum();
		long more = now.getFilledQty() - units, off = now.getSpent() - cost;
		if (estimates.isEmpty() || more < 0)
		{
			return Collections.emptyList();
		}
		long right;
		if (more == 0)
		{
			if (off == 0 || Math.abs(off) >= 2 * units)
			{
				return Collections.emptyList();
			}
			right = estimated + off;
		}
		else if (off < more)
		{
			long left = estimated + off;
			right = left < 0 ? -1 : share(left, estimatedUnits, estimatedUnits + more);
		}
		else
		{
			return Collections.emptyList();
		}
		if (right < 0)
		{
			return Collections.emptyList(); // the exact fills alone cost more than that: this isn't their order
		}
		return priced(estimates, right);
	}

	/** These with {@code gp} between them, by what each was thought to cost. Only the ones that change. */
	private static List<FillRecord> priced(List<FillRecord> estimates, long gp)
	{
		long estimated = estimates.stream().mapToLong(FillRecord::getSpent).sum();
		List<FillRecord> out = new ArrayList<>();
		long weightLeft = estimated > 0 ? estimated : estimates.stream().mapToLong(FillRecord::getQty).sum(), costLeft = gp;
		for (FillRecord f : estimates)
		{
			long weight = estimated > 0 ? f.getSpent() : f.getQty();
			long spent = weight == 0 ? 0 : share(costLeft, weight, weightLeft);
			weightLeft -= weight;
			costLeft -= spent;
			if (spent != f.getSpent())
			{
				out.add(withPrice(f, spent));
			}
		}
		return out;
	}

	/**
	 * The fills to put right in an order that 2.0 recorded before it knew this: more units came for less than the estimate, and got a cost
	 * of 0. The fills cost more than the order, and the site refuses the last ones. None when the estimates don't explain it.
	 */
	public static List<FillRecord> tooHigh(Collection<FillRecord> fills, TradeRecord order)
	{
		List<FillRecord> estimates = fills.stream().filter(EstimatedFills::isEstimate).collect(Collectors.toList());
		long off = order.getSpent() - fills.stream().mapToLong(FillRecord::getSpent).sum();
		long right = estimates.stream().mapToLong(FillRecord::getSpent).sum() + off;
		boolean free = fills.stream().anyMatch(f -> f.getQuality() != Quality.LEGACY && f.getSpent() == 0);
		return off >= 0 || right < 0 || !free || order.getFilledQty() != fills.stream().mapToLong(FillRecord::getQty).sum()
			? Collections.emptyList() : priced(estimates, right);
	}

	private static long share(long gp, long units, long of)
	{
		return units == of ? gp : BigInteger.valueOf(gp).multiply(BigInteger.valueOf(units)).divide(BigInteger.valueOf(of)).longValueExact();
	}

	private static FillRecord withPrice(FillRecord estimate, long spent)
	{
		return estimate.toBuilder().spent(spent).extra(exact(estimate.getExtra())).build();
	}

	/** Extra keys without the mark. */
	static String exact(String extra)
	{
		if (!V1Mapping.isEstimate(extra))
		{
			return extra;
		}
		JsonObject o = new JsonParser().parse(extra).getAsJsonObject();
		o.remove(V1Mapping.EST);
		return o.size() == 0 ? null : o.toString();
	}
}
