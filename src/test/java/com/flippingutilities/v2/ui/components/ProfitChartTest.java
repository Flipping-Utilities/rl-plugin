package com.flippingutilities.v2.ui.components;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.v2.ui.model.ProfitBar;
import java.awt.Rectangle;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.Test;

/** The names under the chart and the values on it, at the sidebar's two widths. */
public class ProfitChartTest
{
	private static final int[] WIDTHS = {218, 201};

	private static List<String> axis(int width, int n, ProfitBar.Unit unit, IntFunction<LocalDateTime> start)
	{
		ProfitChart chart = new ProfitChart();
		chart.setSize(width, 90);
		chart.setBars(IntStream.range(0, n).mapToObj(i -> ProfitBar.of(start.apply(i), unit, 1, false, 1, 0, 0)).collect(Collectors.toList()));
		List<ProfitChart.Label> labels = chart.axis(chart.getFontMetrics(chart.getFont()));
		int end = 0;
		for (ProfitChart.Label l : labels)
		{
			assertTrue("no name touches another", l.getX() >= end);
			end = l.getX() + l.getWidth();
			assertTrue("none is cut", end <= width);
		}
		return labels.stream().map(ProfitChart.Label::getText).collect(Collectors.toList());
	}

	@Test
	public void theFirstStepIsNamed()
	{
		LocalDateTime dec = LocalDate.of(2025, 12, 15).atStartOfDay();
		LocalDateTime jan = LocalDate.of(2026, 1, 1).atStartOfDay();
		LocalDateTime monday = LocalDate.of(2026, 12, 14).atStartOfDay();
		for (int w : WIDTHS)
		{
			assertEquals(Arrays.asList("15 Dec", "22", "29", "5 Jan", "12"), axis(w, 31, ProfitBar.Unit.DAYS, dec::plusDays));
			assertEquals(Arrays.asList("Jan", "Mar", "May", "Jul", "Sep", "Nov"), axis(w, 12, ProfitBar.Unit.MONTHS, jan::plusMonths));
			assertEquals(Arrays.asList("Mon", "Wed", "Fri", "Sun"), axis(w, 7, ProfitBar.Unit.DAYS, monday::plusDays));
			assertEquals(Arrays.asList("00:00", "06:00", "12:00", "18:00"), axis(w, 24, ProfitBar.Unit.HOURS, monday::plusHours));
			// 11:00 and noon have no room next to each other
			List<String> late = axis(w, 36, ProfitBar.Unit.HOURS, i -> monday.plusHours(11 + i));
			assertEquals("11:00", late.get(0));
			assertFalse("12:00".equals(late.get(1)));
			assertTrue(late.contains("Tue"));
			assertEquals("Dec 2025", axis(w, 25, ProfitBar.Unit.MONTHS, i -> jan.minusMonths(1).plusMonths(i)).get(0));
		}
	}

	/** Three bars side by side, each narrower than its value. */
	@Test
	public void valuesNeverMeet()
	{
		for (int w : WIDTHS)
		{
			ProfitChart chart = new ProfitChart();
			chart.setSize(w, 90);
			for (int at : new int[]{0, w / 2, w - 27})
			{
				List<Rectangle> taken = new ArrayList<>(Arrays.asList(new Rectangle(at, 13, 7, 60), new Rectangle(at + 9, 16, 7, 57), new Rectangle(at + 18, 70, 7, 3)));
				for (int i = 0; i < 3; i++)
				{
					Rectangle r = chart.place(35, taken.get(i), true, 73, 76, taken);
					assertNotNull(r);
					assertTrue(r.x >= 0 && r.x + r.width <= w && r.y >= 0 && r.y + r.height <= 73);
					assertTrue(taken.stream().noneMatch(r::intersects));
					taken.add(r);
				}
			}
		}
	}
}
