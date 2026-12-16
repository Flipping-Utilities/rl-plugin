package com.flippingutilities.v2.model;

/**
 * An enum written on the wire by a frozen lowercase name (see docs/v2/records.md). Unknown names decode to null so a
 * newer schema's values never break an older reader.
 */
public interface WireEnum
{
	String wire();

	static <E extends Enum<E> & WireEnum> E lookup(E[] values, String wire)
	{
		if (wire == null)
		{
			return null;
		}
		for (E e : values)
		{
			if (e.wire().equals(wire))
			{
				return e;
			}
		}
		return null;
	}
}
