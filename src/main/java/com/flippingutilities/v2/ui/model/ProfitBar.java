package com.flippingutilities.v2.ui.model;

import java.time.LocalDateTime;
import lombok.Value;

/** Realized profit of one step of the chart's time axis, stacked by kind. The bars of a period add up to its profit. */
@Value
public class ProfitBar
{
	public enum Unit
	{
		MINUTES, HOURS, DAYS, MONTHS, YEARS
	}

	/** Where the step begins, local time. A period can begin after its first step or end before its last. */
	LocalDateTime start;
	Unit unit;
	/** Units in a step (15 minutes, 1 day). */
	int size;
	/** The step hasn't begun: "today" and "this week" show their whole axis. */
	boolean future;
	long flips;
	long recipes;
	long investments;

	public long total()
	{
		return flips + recipes + investments;
	}

	public LocalDateTime end()
	{
		switch (unit)
		{
			case MINUTES:
				return start.plusMinutes(size);
			case HOURS:
				return start.plusHours(size);
			case DAYS:
				return start.plusDays(size);
			case MONTHS:
				return start.plusMonths(size);
			default:
				return start.plusYears(size);
		}
	}
}
