package com.flippingutilities.v2.ui.components;

import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.ProfitBar;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.event.FocusEvent;
import java.awt.event.FocusListener;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.JComponent;
import javax.swing.SwingConstants;
import lombok.Value;

/**
 * Profit per hour, day, month or year: one bar for what a step made in all, up or down from the zero line. The best and the
 * worst step carry their value (each step does when they are few), so there is no scale to read. The pointer or the arrow
 * keys pick a step: its date, value and parts (flips, recipes, investments) take the place of the axis. A click or Enter
 * opens it.
 */
public class ProfitChart extends JComponent
{
	private static final int AXIS_H = 14;
	/** Room for a value above the best bar, or under the worst. */
	private static final int VALUE_H = 13;
	/** Free pixels between two axis labels. */
	private static final int LABEL_GAP = 6;
	/** So many days are named by weekday; the last 7 days begin in an eighth. */
	private static final int WEEK = 8;
	/** So many steps with a sale carry their value each. */
	private static final int FEW = 3;
	private static final Color HOVER = new Color(0x30, 0x30, 0x30);

	private List<ProfitBar> bars = Collections.emptyList();
	private Consumer<ProfitBar> onOpen = b -> { };
	private int hover = -1;
	/** The step the arrow keys are on; -1 without the keyboard. */
	private int cursor = -1;

	public ProfitChart()
	{
		setFont(Theme.small());
		setFocusable(true);
		MouseAdapter mouse = new MouseAdapter()
		{
			@Override
			public void mouseMoved(MouseEvent e)
			{
				hover(barAt(e.getX()));
			}

			@Override
			public void mouseExited(MouseEvent e)
			{
				hover(-1);
			}

			@Override
			public void mouseReleased(MouseEvent e)
			{
				if (e.getButton() == MouseEvent.BUTTON1 && contains(e.getPoint()))
				{
					open(barAt(e.getX()));
				}
			}
		};
		addMouseListener(mouse);
		addMouseMotionListener(mouse);
		addKeyListener(new KeyAdapter()
		{
			@Override
			public void keyPressed(KeyEvent e)
			{
				onKey(e);
			}
		});
		addFocusListener(new FocusListener()
		{
			@Override
			public void focusGained(FocusEvent e)
			{
				moveTo(current());
			}

			@Override
			public void focusLost(FocusEvent e)
			{
				moveTo(-1);
			}
		});
	}

	/** What a click on a step does. */
	public void onOpen(Consumer<ProfitBar> onOpen)
	{
		this.onOpen = onOpen;
	}

	public void setBars(List<ProfitBar> bars)
	{
		if (!bars.equals(this.bars))
		{
			boolean other = bars.size() != this.bars.size();
			this.bars = bars;
			if (other)
			{
				// another period: the step under the pointer or the cursor is another one
				hover = -1;
				cursor = cursor < 0 ? -1 : current();
			}
			repaint();
		}
	}

	public List<ProfitBar> getBars()
	{
		return bars;
	}

	/** Opens the step at {@code i}, as a click does. */
	public void open(int i)
	{
		if (opens(i))
		{
			onOpen.accept(bars.get(i));
		}
	}

	/** The only step of a period is that period. */
	private boolean opens(int i)
	{
		return i >= 0 && i < bars.size() && bars.size() > 1 && !bars.get(i).isFuture();
	}

	/** Puts the arrow keys back on the step they came from; without the keyboard here it does nothing. */
	public void returnTo(int i)
	{
		if (cursor >= 0 && opens(i))
		{
			moveTo(i);
		}
	}

	private void hover(int i)
	{
		if (i != hover)
		{
			hover = i;
			setCursor(opens(i) ? Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) : Cursor.getDefaultCursor());
			repaint();
		}
	}

	private void moveTo(int i)
	{
		cursor = i;
		repaint();
		if (accessibleContext != null)
		{
			accessibleContext.firePropertyChange(AccessibleContext.ACCESSIBLE_NAME_PROPERTY, null, accessibleContext.getAccessibleName());
		}
	}

	private void onKey(KeyEvent e)
	{
		// Alt+Left is the sidebar's Back
		if (bars.isEmpty() || e.getModifiersEx() != 0)
		{
			return;
		}
		switch (e.getKeyCode())
		{
			case KeyEvent.VK_LEFT:
				moveTo(Math.max(0, cursor - 1));
				break;
			case KeyEvent.VK_RIGHT:
				moveTo(Math.min(current(), cursor + 1));
				break;
			case KeyEvent.VK_HOME:
				moveTo(0);
				break;
			case KeyEvent.VK_END:
				moveTo(current());
				break;
			case KeyEvent.VK_ENTER:
			case KeyEvent.VK_SPACE:
				open(cursor);
				break;
			default:
				return;
		}
		e.consume();
	}

	/** The step running now, else the last one. */
	private int current()
	{
		int i = bars.size() - 1;
		while (i > 0 && bars.get(i).isFuture())
		{
			i--;
		}
		return i;
	}

	private int barAt(int x)
	{
		int i = bars.isEmpty() ? -1 : (int) Math.floor(x * (double) bars.size() / Math.max(1, getWidth()));
		return i >= 0 && i < bars.size() && !bars.get(i).isFuture() ? i : -1;
	}

	/** The left edge of a step; of the one after the last: the right end. */
	private int x(int i)
	{
		return (int) Math.round(i * (double) getWidth() / bars.size());
	}

	/** The best (or worst) step's place, or -1 when no step made (or lost) anything. */
	private int extreme(boolean best)
	{
		int at = -1;
		for (int i = 0; i < bars.size(); i++)
		{
			long v = bars.get(i).total();
			if (best ? v > (at < 0 ? 0 : bars.get(at).total()) : v < (at < 0 ? 0 : bars.get(at).total()))
			{
				at = i;
			}
		}
		return at;
	}

	// ---- words ------------------------------------------------------------------------------------------------------

	/** "Fri 11 Dec", "Fri 11 Dec from 18:00" when the period begins in it, "Fri 11 Dec 14:00", "December 2026", "2026". */
	public static String when(ProfitBar b)
	{
		LocalDate day = b.getStart().toLocalDate();
		LocalDate from = b.getFrom().toLocalDate();
		String time = b.getFrom().toLocalTime().truncatedTo(ChronoUnit.MINUTES).toString();
		String since = b.isCut() ? " from " + from.getDayOfMonth() + " " + month(from) : "";
		switch (b.getUnit())
		{
			case MINUTES:
			case HOURS:
				return UiFormat.day(day) + " " + time;
			case DAYS:
				return UiFormat.day(day) + (b.isCut() ? " from " + time : "");
			case MONTHS:
				return day.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + day.getYear() + since;
			default:
				return day.getYear() + since;
		}
	}

	/** ", recipes +896K": what of it isn't plain flips; the rest is. */
	static String parts(ProfitBar b)
	{
		StringBuilder sb = new StringBuilder();
		if (b.getRecipes() != 0)
		{
			sb.append(", recipes ").append(b.getRecipes() == b.total() ? "only" : UiFormat.signedGp(b.getRecipes()));
		}
		if (b.getInvestments() != 0)
		{
			sb.append(", investments ").append(b.getInvestments() == b.total() ? "only" : UiFormat.signedGp(b.getInvestments()));
		}
		return sb.toString();
	}

	private String describe(int i)
	{
		ProfitBar b = bars.get(i);
		return when(b) + " " + UiFormat.signedGp(b.total()) + parts(b);
	}

	@Override
	public AccessibleContext getAccessibleContext()
	{
		// a bare JComponent has no accessible context of its own
		if (accessibleContext == null)
		{
			accessibleContext = new AccessibleJComponent()
			{
				@Override
				public String getAccessibleName()
				{
					if (cursor >= 0 && cursor < bars.size())
					{
						return describe(cursor);
					}
					int best = extreme(true);
					int worst = extreme(false);
					return "Profit over time" + (best < 0 ? "" : ", best " + describe(best)) + (worst < 0 ? "" : ", worst " + describe(worst));
				}

				@Override
				public AccessibleRole getAccessibleRole()
				{
					return AccessibleRole.CANVAS;
				}
			};
		}
		return accessibleContext;
	}

	// ---- painting ---------------------------------------------------------------------------------------------------

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, 90);
	}

	@Override
	protected void paintComponent(Graphics g0)
	{
		if (bars.isEmpty())
		{
			return;
		}
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			paintBars(g);
			int shown = hover >= 0 ? hover : cursor;
			if (shown >= 0 && shown < bars.size())
			{
				paintReading(g, bars.get(shown));
			}
			else
			{
				paintAxis(g);
			}
		}
		finally
		{
			g.dispose();
		}
	}

	private void paintBars(Graphics2D g)
	{
		List<Integer> named = named();
		boolean up = named.stream().anyMatch(i -> bars.get(i).total() > 0);
		boolean down = named.stream().anyMatch(i -> bars.get(i).total() < 0);
		int end = getHeight() - AXIS_H;
		int top = up ? VALUE_H : 2;
		// the pixel more is the zero line: bars that go down begin under it
		int bottom = end - (down ? VALUE_H + 1 : 2);
		double max = Math.max(0, bars.stream().mapToLong(ProfitBar::total).max().orElse(0));
		double min = Math.min(0, bars.stream().mapToLong(ProfitBar::total).min().orElse(0));
		double scale = max == min ? 0 : (bottom - top) / (max - min);
		int zero = max == min ? bottom : top + (int) Math.round(max * scale);
		List<Rectangle> taken = new ArrayList<>();
		for (int i = 0; i < bars.size(); i++)
		{
			int x = x(i);
			int w = x(i + 1) - x;
			if (i == hover || i == cursor)
			{
				g.setColor(HOVER);
				g.fillRect(x, 0, w, end);
			}
			long v = bars.get(i).total();
			int gap = w > 14 ? 4 : w > 4 ? 2 : 1;
			int h = v == 0 ? 0 : Math.max(1, (int) Math.round(Math.abs(v) * scale));
			Rectangle bar = new Rectangle(x + gap / 2, v > 0 ? zero - h : zero + 1, Math.max(2, w - gap), h);
			taken.add(bar);
			g.setColor(v > 0 ? Theme.GAIN : Theme.LOSS);
			g.fillRect(bar.x, bar.y, bar.width, bar.height);
		}
		g.setColor(Theme.MID);
		g.fillRect(0, zero, getWidth(), 1);
		FontMetrics fm = g.getFontMetrics(getFont());
		for (int i : named)
		{
			String text = UiFormat.signedGp(bars.get(i).total());
			Rectangle at = place(fm.stringWidth(text), taken.get(i), bars.get(i).total() > 0, zero, end, taken);
			if (at != null)
			{
				Txt.paintSegs(g, Collections.singletonList(Seg.of(text, Theme.TEXT)), getFont(), SwingConstants.LEFT, at.x, at.y, at.width + 1, at.height);
				// two values next to each other would read as one
				at.grow(4, 0);
				taken.add(at);
			}
		}
		if (cursor >= 0)
		{
			Theme.outline(g, x(cursor), 0, Math.max(4, x(cursor + 1) - x(cursor)), end);
		}
	}

	/** The steps that carry their value, the biggest first: all of them when they are few, else the best and the worst. */
	private List<Integer> named()
	{
		List<Integer> sold = IntStream.range(0, bars.size()).filter(i -> bars.get(i).total() != 0).boxed().collect(Collectors.toList());
		if (sold.size() == 1)
		{
			// the profit above the chart
			return Collections.emptyList();
		}
		if (sold.size() > FEW)
		{
			int best = extreme(true);
			int worst = extreme(false);
			sold.removeIf(i -> i != best && i != worst);
		}
		sold.sort(Comparator.comparingLong(i -> -Math.abs(bars.get(i).total())));
		return sold;
	}

	/**
	 * Where the value of a bar goes: at the bar's end, or as near to it as there is room. Never over a bar or another value,
	 * nor on the other side of the zero line, nor cut by an edge. Null without any room.
	 */
	Rectangle place(int w, Rectangle bar, boolean gain, int zero, int end, List<Rectangle> taken)
	{
		int wantX = Math.max(0, Math.min(getWidth() - w, bar.x + (bar.width - w) / 2));
		int wantY = gain ? bar.y - VALUE_H : bar.y + bar.height;
		Rectangle best = null;
		int nearest = Integer.MAX_VALUE;
		for (int y = gain ? 0 : zero + 1; y + VALUE_H <= (gain ? zero : end); y++)
		{
			int away = 2 * Math.abs(y - wantY);
			for (int d = 0; d < getWidth() && d + away < nearest; d++)
			{
				for (int x : new int[]{wantX - d, wantX + d})
				{
					Rectangle r = new Rectangle(x, y, w, VALUE_H);
					if (x >= 0 && x + w <= getWidth() && d + away < nearest && taken.stream().noneMatch(r::intersects))
					{
						best = r;
						nearest = d + away;
					}
				}
			}
		}
		return best;
	}

	/** The picked step in place of the axis; where that is too long the weekday goes first, then the parts. */
	private void paintReading(Graphics2D g, ProfitBar b)
	{
		String when = when(b);
		Seg made = Seg.of("  " + UiFormat.signedGp(b.total()), Theme.profit(b.total()));
		Seg parts = Seg.of(parts(b), Theme.DETAIL);
		List<Seg> line = Arrays.asList(Seg.of(when, Theme.TEXT), made, parts);
		if (Txt.width(g, line, getFont()) > getWidth())
		{
			line = Arrays.asList(Seg.of(when.replaceFirst("^(Mon|Tue|Wed|Thu|Fri|Sat|Sun) ", ""), Theme.TEXT), made, parts);
		}
		if (Txt.width(g, line, getFont()) > getWidth())
		{
			line = Arrays.asList(Seg.of(when, Theme.TEXT), made);
		}
		Txt.paintSegs(g, line, getFont(), SwingConstants.CENTER, 0, getHeight() - AXIS_H + 1, getWidth(), AXIS_H);
	}

	/** A word under the bars. */
	@Value
	static class Label
	{
		String text;
		int x;
		int width;
	}

	private void paintAxis(Graphics2D g)
	{
		for (Label l : axis(g.getFontMetrics(getFont())))
		{
			Txt.paintSegs(g, Collections.singletonList(Seg.of(l.text, Theme.MUTED)), getFont(), SwingConstants.LEFT, l.x, getHeight() - AXIS_H + 1,
				l.width + 1, AXIS_H);
		}
	}

	/** The first step is named (hours: the first with room; months of several years: the first round one), then every so many: as few steps between two as leave the names room. */
	List<Label> axis(FontMetrics fm)
	{
		int[] rounds = rounds();
		for (int every : rounds)
		{
			List<Label> labels = axis(fm, every, false);
			if (labels != null)
			{
				return labels;
			}
		}
		return axis(fm, rounds[rounds.length - 1], true);
	}

	/** @param drop leave out a name without room, else it makes this null */
	private List<Label> axis(FontMetrics fm, int every, boolean drop)
	{
		List<Label> out = new ArrayList<>();
		int before = -1;
		int free = 0;
		for (int i = 0; i < bars.size(); i++)
		{
			if (!marks(i, every) && (i > 0 || years()))
			{
				continue;
			}
			String text = label(i, before);
			int w = fm.stringWidth(text);
			// under the middle of its step; the name of a narrow day or month begins with it, as the next steps are part of it
			int x = wide() || bars.get(i).isClock() ? Math.max(0, (x(i) + x(i + 1) - w) / 2) : x(i);
			if (x < free)
			{
				if (before == 0 && bars.get(i).isClock())
				{
					// the first hour has no room under its middle, or is just before a round one: this one says more
					out.clear();
				}
				else if (drop)
				{
					continue;
				}
				else
				{
					return null;
				}
			}
			if (x + w <= getWidth())
			{
				out.add(new Label(text, x, w));
				before = i;
				free = x + w + LABEL_GAP;
			}
		}
		return out;
	}

	/** Few days or months: weekdays, or a year's months. */
	private boolean wide()
	{
		ProfitBar.Unit unit = bars.get(0).getUnit();
		return unit == ProfitBar.Unit.DAYS ? bars.size() <= WEEK : !bars.get(0).isClock() && bars.size() <= 12;
	}

	/** Round numbers of hours, days or months between two names. */
	private int[] rounds()
	{
		ProfitBar b = bars.get(0);
		switch (b.getUnit())
		{
			case MINUTES:
			case HOURS:
				int minutes = minutes(b);
				return Arrays.stream(new int[]{15, 30, 60, 120, 180, 360, 720}).filter(m -> m % minutes == 0).map(m -> m / minutes).toArray();
			case DAYS:
				// every second weekday says enough
				return bars.size() <= 4 ? new int[]{1} : bars.size() <= WEEK ? new int[]{2} : bars.size() <= 16 ? new int[]{2, 3, 5, 7} : new int[]{7, 14, 28};
			case MONTHS:
				return new int[]{1, 2, 3, 6, 12, 24};
			default:
				return new int[]{1, 2, 5, 10};
		}
	}

	/** Months of several years: each January says its year. */
	private boolean years()
	{
		return bars.get(0).getUnit() == ProfitBar.Unit.MONTHS && !wide();
	}

	/** Hours stand on round ones, and months of several years count from January; days, other months and years from the first. */
	private boolean marks(int i, int every)
	{
		ProfitBar b = bars.get(i);
		if (years())
		{
			LocalDate month = b.getStart().toLocalDate();
			return (month.getYear() * 12 + month.getMonthValue() - 1) % every == 0;
		}
		return b.isClock() ? b.getStart().toLocalTime().toSecondOfDay() / 60 % (every * minutes(b)) == 0 : i % every == 0;
	}

	private static int minutes(ProfitBar b)
	{
		return b.getUnit() == ProfitBar.Unit.HOURS ? 60 : b.getSize();
	}

	/** What a step is called after the one named before it: "15 Dec", "22", "29", "5 Jan". */
	private String label(int i, int before)
	{
		ProfitBar b = bars.get(i);
		LocalDate day = b.getStart().toLocalDate();
		LocalDate first = bars.get(0).getStart().toLocalDate();
		LocalDate last = bars.get(bars.size() - 1).getStart().toLocalDate();
		LocalDate named = before < 0 ? null : bars.get(before).getStart().toLocalDate();
		switch (b.getUnit())
		{
			case MINUTES:
			case HOURS:
				return b.getStart().toLocalTime().toSecondOfDay() == 0 && !first.equals(last) ? weekday(day) : b.getStart().toLocalTime().toString();
			case DAYS:
				return bars.size() <= WEEK ? weekday(day)
					: day.getDayOfMonth() + (named != null && named.getMonth() == day.getMonth() ? "" : " " + month(day));
			case MONTHS:
				if (years())
				{
					return day.getMonthValue() == 1 ? String.valueOf(day.getYear()) : month(day);
				}
				return month(day) + (first.getYear() == last.getYear() || named != null && named.getYear() == day.getYear() ? "" : " " + day.getYear());
			default:
				return String.valueOf(day.getYear());
		}
	}

	private static String weekday(LocalDate day)
	{
		return day.getDayOfWeek().getDisplayName(TextStyle.SHORT, Locale.ENGLISH);
	}

	private static String month(LocalDate day)
	{
		// the first three letters: Java 11 says "Sept" in some locales' data
		return day.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH).substring(0, 3);
	}
}
