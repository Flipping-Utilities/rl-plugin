package com.flippingutilities.v2.ui.components;

import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.ProfitBar;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.FocusEvent;
import java.awt.event.FocusListener;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.JComponent;
import javax.swing.SwingConstants;

/**
 * Profit per hour, day, month or year: one bar for what a step made in all, up or down from the zero line. The best and the
 * worst step carry their value, so there is no scale to read. The pointer or the arrow keys pick a step: its date, value
 * and parts (flips, recipes, investments) take the place of the axis. A click or Enter opens a day, a month or a year.
 */
public class ProfitChart extends JComponent
{
	private static final int AXIS_H = 14;
	/** Room for a value above the best bar, or under the worst. */
	private static final int VALUE_H = 13;
	/** Free pixels between two axis labels. */
	private static final int LABEL_GAP = 6;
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

	/** What a click on a day, a month or a year does. */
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

	/** An hour has no page of its own, and the only step of a period is that period. */
	private boolean opens(int i)
	{
		if (i < 0 || i >= bars.size() || bars.size() < 2 || bars.get(i).isFuture())
		{
			return false;
		}
		ProfitBar.Unit unit = bars.get(i).getUnit();
		return unit != ProfitBar.Unit.MINUTES && unit != ProfitBar.Unit.HOURS;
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

	/** "Fri 11 Dec", "Fri 11 Dec 14:00", "December 2026", "2026". */
	public static String when(ProfitBar b)
	{
		LocalDate day = b.getStart().toLocalDate();
		switch (b.getUnit())
		{
			case MINUTES:
			case HOURS:
				return UiFormat.day(day) + " " + b.getStart().toLocalTime();
			case DAYS:
				return UiFormat.day(day);
			case MONTHS:
				return day.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + day.getYear();
			default:
				return String.valueOf(day.getYear());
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
		int best = extreme(true);
		int worst = extreme(false);
		// one bar alone is the period's profit, which stands above in big
		boolean values = bars.stream().filter(b -> b.total() != 0).count() > 1;
		int end = getHeight() - AXIS_H;
		int top = values && best >= 0 ? VALUE_H : 2;
		int bottom = end - (values && worst >= 0 ? VALUE_H : 2);
		double max = best < 0 ? 0 : bars.get(best).total();
		double min = worst < 0 ? 0 : bars.get(worst).total();
		double scale = max == min ? 0 : (bottom - top) / (max - min);
		int zero = max == min ? bottom : top + (int) Math.round(max * scale);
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
			if (v != 0)
			{
				int gap = w > 14 ? 4 : w > 4 ? 2 : 1;
				int h = Math.max(1, (int) Math.round(Math.abs(v) * scale));
				g.setColor(v > 0 ? Theme.GAIN : Theme.LOSS);
				g.fillRect(x + gap / 2, v > 0 ? zero - h : zero + 1, Math.max(2, w - gap), h);
			}
		}
		g.setColor(Theme.MID);
		g.fillRect(0, zero, getWidth(), 1);
		if (values && best >= 0)
		{
			value(g, best, zero - (int) Math.round(max * scale) - VALUE_H);
		}
		if (values && worst >= 0)
		{
			value(g, worst, zero + (int) Math.round(-min * scale) + 1);
		}
		if (cursor >= 0)
		{
			Theme.outline(g, x(cursor), 0, Math.max(4, x(cursor + 1) - x(cursor)), end);
		}
	}

	/** The value of a bar, centred on it as far as the edges allow. */
	private void value(Graphics2D g, int i, int y)
	{
		String text = UiFormat.signedGp(bars.get(i).total());
		centred(g, Seg.of(text, Theme.TEXT), (x(i) + x(i + 1)) / 2, y, VALUE_H);
	}

	private void centred(Graphics2D g, Seg s, int middle, int y, int h)
	{
		int w = g.getFontMetrics(getFont()).stringWidth(s.getText());
		int x = Math.max(0, Math.min(getWidth() - w, middle - w / 2));
		Txt.paintSegs(g, Collections.singletonList(s), getFont(), SwingConstants.LEFT, x, y, w + 1, h);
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

	private void paintAxis(Graphics2D g)
	{
		FontMetrics fm = g.getFontMetrics(getFont());
		int every = every(fm);
		int now = current();
		// from the right: days count back from today, so today's label is the one that may never give way
		int free = getWidth();
		for (int i = bars.size() - 1; i >= 0; i--)
		{
			if (!marks(i, every))
			{
				continue;
			}
			String label = label(i);
			int w = fm.stringWidth(label);
			boolean clock = clock(i);
			// an hour begins at its bar's left edge and a date ends at its bar's right edge, so the ones at the chart's own
			// edges stand like the others; a weekday or a month stands under the middle
			boolean date = bars.get(i).getUnit() == ProfitBar.Unit.DAYS && bars.size() > 8;
			int x = Math.max(0, Math.min(getWidth() - w, clock ? x(i) : date ? x(i + 1) - w : (x(i) + x(i + 1) - w) / 2));
			// a date without room before its bar would crowd the next one
			if (x + w <= free && !(date && x(i + 1) < w))
			{
				Color c = i == now && !clock ? Theme.TEXT : Theme.MUTED;
				Txt.paintSegs(g, Collections.singletonList(Seg.of(label, c)), getFont(), SwingConstants.LEFT, x, getHeight() - AXIS_H + 1, w + 1, AXIS_H);
				free = x - LABEL_GAP / 2;
			}
		}
	}

	private boolean clock(int i)
	{
		ProfitBar.Unit unit = bars.get(i).getUnit();
		return unit == ProfitBar.Unit.HOURS || unit == ProfitBar.Unit.MINUTES;
	}

	/** How many steps stand between two labels, so that they never touch: a round number of hours, days or months. */
	private int every(FontMetrics fm)
	{
		int[] rounds;
		String widest;
		ProfitBar b = bars.get(0);
		switch (b.getUnit())
		{
			case MINUTES:
			case HOURS:
				int minutes = b.getUnit() == ProfitBar.Unit.HOURS ? 60 : b.getSize();
				rounds = Arrays.stream(new int[]{5, 10, 15, 30, 60, 120, 180, 360, 720}).filter(m -> m % minutes == 0).map(m -> m / minutes).toArray();
				widest = "20:00";
				break;
			case DAYS:
				rounds = new int[]{1, 2, 3, 5, 7, 14};
				widest = bars.size() <= 8 ? "Wed" : "20 Nov";
				break;
			case MONTHS:
				rounds = new int[]{1, 2, 3, 6, 12};
				widest = "2026";
				break;
			default:
				rounds = new int[]{1, 2, 5};
				widest = "2026";
		}
		double slot = getWidth() / (double) bars.size();
		int need = fm.stringWidth(widest) + LABEL_GAP;
		return Arrays.stream(rounds).filter(r -> r * slot >= need).findFirst().orElse(rounds[rounds.length - 1]);
	}

	/** Hours and months stand on round ones; days and years count back from the one running now, so that one is named. */
	private boolean marks(int i, int every)
	{
		ProfitBar b = bars.get(i);
		switch (b.getUnit())
		{
			case MINUTES:
				return b.getStart().toLocalTime().toSecondOfDay() / 60 / b.getSize() % every == 0;
			case HOURS:
				return b.getStart().getHour() % every == 0;
			case MONTHS:
				return bars.size() > 12 ? (b.getStart().getMonthValue() - 1) % every == 0 : Math.floorMod(current() - i, every) == 0;
			default:
				return Math.floorMod(current() - i, every) == 0;
		}
	}

	private String label(int i)
	{
		ProfitBar b = bars.get(i);
		LocalDate day = b.getStart().toLocalDate();
		switch (b.getUnit())
		{
			case MINUTES:
			case HOURS:
				boolean oneDay = bars.get(0).getStart().toLocalDate().equals(bars.get(bars.size() - 1).getStart().toLocalDate());
				return b.getStart().getHour() == 0 && b.getStart().getMinute() == 0 && !oneDay ? weekday(day) : b.getStart().toLocalTime().toString();
			case DAYS:
				return bars.size() <= 8 ? weekday(day) : day.getDayOfMonth() + " " + month(day);
			case MONTHS:
				return bars.size() > 12 && day.getMonthValue() == 1 ? String.valueOf(day.getYear()) : month(day);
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
