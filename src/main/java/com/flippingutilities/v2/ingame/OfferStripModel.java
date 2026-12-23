package com.flippingutilities.v2.ingame;

import java.util.ArrayList;
import java.util.List;

/**
 * Which chips show where: on the offer screen the side's first price and quantity chips, as many as there is room for; in
 * the price or quantity box every chip of that kind. A chip without a value for this item ("Last sell" before any sale)
 * stays out; its key keeps working (keys follow the options, not the chips).
 */
final class OfferStripModel
{
	private OfferStripModel()
	{
	}

	/** The first chips with a value to fill in: none left to buy is nothing to press, and the line over Confirm says why. */
	static List<Chip> withValue(List<Chip> chips, int max)
	{
		List<Chip> out = new ArrayList<>(Math.min(max, chips.size()));
		for (Chip c : chips)
		{
			if (c.enabled() && c.getValue() > 0 && out.size() < max)
			{
				out.add(c);
			}
		}
		return out;
	}

	/**
	 * For the offer screen: without keys, which only work in the price or quantity box, and with the chosen chip marked.
	 *
	 * @param chosen the chip whose value waits for its box, or null
	 */
	static List<Chip> onPanel(List<Chip> chips, int max, LiveLoop.Pending chosen)
	{
		List<Chip> out = withValue(chips, max);
		for (int i = 0; i < out.size(); i++)
		{
			Chip c = out.get(i);
			out.set(i, c.toBuilder().hotkey(null).preselected(chosen == null ? c.isPreselected() : chosen.is(c)).build());
		}
		return out;
	}
}
