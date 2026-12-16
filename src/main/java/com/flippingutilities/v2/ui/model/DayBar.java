package com.flippingutilities.v2.ui.model;

import java.time.LocalDate;
import lombok.Value;

/** Realized profit of one day (or one week when the period is long), stacked by kind. */
@Value
public class DayBar
{
	LocalDate day;
	/** Days covered (1 for daily bars, 7 for weekly). */
	int days;
	long flips;
	long recipes;
	long investments;

	public long total()
	{
		return flips + recipes + investments;
	}
}
