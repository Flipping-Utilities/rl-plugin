package com.flippingutilities.v2.model;

/**
 * Where an open lot lives. Internal names are frozen; the UI names are Flip stock / Investments / Kept.
 */
public enum Pool implements WireEnum
{
	/** Flip stock: default short-term trading stock, consumed by causal FIFO. */
	FLIP("flip", "Flip stock"),
	/** Investments: long-term holdings, held out of flip matching; realized when sold from this pool. */
	MERCH("merch", "Investments"),
	/** Kept: items for own use (gear you wield). A reverse flip's displaced buy lands here. */
	PERSONAL("personal", "Kept");

	private final String wire;
	private final String label;

	Pool(String wire, String label)
	{
		this.wire = wire;
		this.label = label;
	}

	/** The name shown in the UI (never the internal name). */
	public String label()
	{
		return label;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static Pool fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
