package com.flippingutilities.flips;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class FlipReport
{
	private final List<ComputedFlip> flips = new ArrayList<>();
	private final List<UnmatchedSale> unmatched = new ArrayList<>();

	public void addAll(FlipReport other)
	{
		flips.addAll(other.flips);
		unmatched.addAll(other.unmatched);
	}
}
