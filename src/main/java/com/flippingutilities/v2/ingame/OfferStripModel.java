package com.flippingutilities.v2.ingame;

import java.util.ArrayList;
import java.util.List;

/**
 * Which chips the strip shows where. The panel has room for about six chips (four on the right of Confirm, two on
 * the left), so it shows the side's core price chips first and then its quantity chips; the chatbox prompt is about
 * one value, so it shows every chip of that kind. A chip with no value for this item ("Last sell" before any sale) is
 * left out instead of taking a slot to say "no data"; its key stays bound (keys follow the options, not the chips).
 */
public final class OfferStripModel
{
	static final int PANEL_PRICE_CHIPS = 4;
	static final int PANEL_QUANTITY_CHIPS = 2;

	private OfferStripModel()
	{
	}

	public static List<Chip> panelChips(ChipResolver.ChipSet set)
	{
		List<Chip> out = new ArrayList<>(PANEL_PRICE_CHIPS + PANEL_QUANTITY_CHIPS);
		List<Chip> price = withData(set.getPrice());
		List<Chip> quantity = withData(set.getQuantity());
		for (int i = 0; i < price.size() && i < PANEL_PRICE_CHIPS; i++)
		{
			out.add(withoutKey(price.get(i)));
		}
		for (int i = 0; i < quantity.size() && i < PANEL_QUANTITY_CHIPS; i++)
		{
			out.add(withoutKey(quantity.get(i)));
		}
		return out;
	}

	/** Hotkeys only work while the price/quantity prompt is open, so panel chips show no key badge. */
	static Chip withoutKey(Chip c)
	{
		return c.getHotkey() == null ? c : c.toBuilder().hotkey(null).build();
	}

	public static List<Chip> promptChips(ChipResolver.ChipSet set, boolean quantityPrompt)
	{
		return withData(quantityPrompt ? set.getQuantity() : set.getPrice());
	}

	/** The chips that have a value to fill in. */
	static List<Chip> withData(List<Chip> chips)
	{
		List<Chip> out = new ArrayList<>(chips.size());
		for (Chip c : chips)
		{
			if (c.enabled())
			{
				out.add(c);
			}
		}
		return out;
	}
}
