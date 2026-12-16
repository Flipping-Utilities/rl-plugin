package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import lombok.Value;

/**
 * Before/after numbers of a change, shown before it is applied (Unresolved choices, Move to…, swap). Values are
 * pre-formatted by the source because a preview mixes gp, counts and words ("open" -> "used").
 */
@Value
public class ChangePreview
{
	public static final ChangePreview NONE = new ChangePreview(Collections.emptyList());

	List<Line> lines;

	@Value
	public static class Line
	{
		String label;
		/** Null when only the after value matters ("unchanged"). */
		String before;
		String after;
		/** +1 the after value is better, -1 worse, 0 neutral. */
		int direction;
	}
}
