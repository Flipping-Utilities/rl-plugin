package com.flippingutilities.v2.ui.offer;

import com.flippingutilities.model.Option;
import com.flippingutilities.utilities.InvalidOptionException;
import com.flippingutilities.v2.ingame.ChipResolver;
import com.flippingutilities.v2.ingame.Hotkey;
import com.flippingutilities.v2.ui.model.OfferSetupSource.OptionRow;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The offer setup screen's edits as pure functions over immutable rows (each returns a new list), and the conversion
 * to and from the saved {@link Option}s. Kept apart from the Swing screen so it is tested without a UI.
 */
public final class OfferSetupModel
{
	public static final List<String> PRICE_SOURCES = Collections.unmodifiableList(Arrays.asList(Option.PRICE_OPTIONS));
	public static final List<String> QUANTITY_SOURCES = Collections.unmodifiableList(Arrays.asList(Option.QUANTITY_OPTIONS));

	private OfferSetupModel()
	{
	}

	public static OptionRow row(Option o)
	{
		return new OptionRow(o.isQuantityOption(), o.getProperty(), o.getModifier() == null ? "+0" : o.getModifier(),
			o.getKeyCode(), o.getModifiers());
	}

	public static List<OptionRow> rows(List<Option> options)
	{
		List<OptionRow> out = new ArrayList<>();
		for (Option o : options)
		{
			if (o != null && o.getProperty() != null)
			{
				out.add(row(o));
			}
		}
		return Collections.unmodifiableList(out);
	}

	/** The saved option of a row: the legacy one-letter key is kept in sync, so 1.x still matches plain letters. */
	public static Option option(OptionRow r)
	{
		Option o = new Option("", r.getProperty(), r.getModifier(), r.isQuantity());
		o.setHotkey(r.getKeyCode() == 0 ? null : new Hotkey(r.getKeyCode(), r.getModifiers()));
		return o;
	}

	public static List<Option> options(List<OptionRow> rows)
	{
		List<Option> out = new ArrayList<>();
		for (OptionRow r : rows)
		{
			out.add(option(r));
		}
		return out;
	}

	/** "Ctrl+O", "F2", or "No key". */
	public static String hotkeyLabel(OptionRow r)
	{
		return r.getKeyCode() == 0 ? "No key" : new Hotkey(r.getKeyCode(), r.getModifiers()).label();
	}

	/** Null when the modifier works, else a short reason ("+2", "-5" and "*0.9" do). */
	public static String modifierProblem(String modifier)
	{
		try
		{
			ChipResolver.applyModifier(modifier == null ? null : modifier.trim(), 1_000);
			return null;
		}
		catch (InvalidOptionException e)
		{
			return e.getMessage();
		}
	}

	/** Another row (not {@code except}) with the same hotkey on the same side, or -1. Each key is one option per side. */
	public static int clash(List<OptionRow> rows, int except, boolean quantity, int keyCode, int modifiers)
	{
		if (keyCode == 0)
		{
			return -1;
		}
		for (int i = 0; i < rows.size(); i++)
		{
			OptionRow r = rows.get(i);
			if (i != except && r.isQuantity() == quantity && r.getKeyCode() == keyCode && r.getModifiers() == modifiers)
			{
				return i;
			}
		}
		return -1;
	}

	/** Sets row {@code i}'s hotkey (null clears it); a row of the same side holding that key loses it. */
	public static List<OptionRow> withHotkey(List<OptionRow> rows, int i, Hotkey key)
	{
		List<OptionRow> out = new ArrayList<>(rows);
		OptionRow r = out.get(i);
		int code = key == null ? 0 : key.getKeyCode();
		int mods = key == null ? 0 : key.getModifiers();
		int other = clash(rows, i, r.isQuantity(), code, mods);
		if (other >= 0)
		{
			OptionRow o = out.get(other);
			out.set(other, new OptionRow(o.isQuantity(), o.getProperty(), o.getModifier(), 0, 0));
		}
		out.set(i, new OptionRow(r.isQuantity(), r.getProperty(), r.getModifier(), code, mods));
		return Collections.unmodifiableList(out);
	}

	public static List<OptionRow> withProperty(List<OptionRow> rows, int i, String property)
	{
		List<OptionRow> out = new ArrayList<>(rows);
		OptionRow r = out.get(i);
		out.set(i, new OptionRow(r.isQuantity(), property, r.getModifier(), r.getKeyCode(), r.getModifiers()));
		return Collections.unmodifiableList(out);
	}

	/** Sets the modifier when it works; returns {@code rows} unchanged otherwise. */
	public static List<OptionRow> withModifier(List<OptionRow> rows, int i, String modifier)
	{
		if (modifierProblem(modifier) != null)
		{
			return rows;
		}
		List<OptionRow> out = new ArrayList<>(rows);
		OptionRow r = out.get(i);
		out.set(i, new OptionRow(r.isQuantity(), r.getProperty(), modifier.trim(), r.getKeyCode(), r.getModifiers()));
		return Collections.unmodifiableList(out);
	}

	/** Adds a price option (undercut) or a quantity option (GE limit) at the end of its side, without a hotkey. */
	public static List<OptionRow> add(List<OptionRow> rows, boolean quantity)
	{
		List<OptionRow> out = new ArrayList<>(rows);
		out.add(new OptionRow(quantity, quantity ? Option.GE_LIMIT : Option.UNDERCUT, "+0", 0, 0));
		return Collections.unmodifiableList(out);
	}

	public static List<OptionRow> remove(List<OptionRow> rows, int i)
	{
		List<OptionRow> out = new ArrayList<>(rows);
		out.remove(i);
		return Collections.unmodifiableList(out);
	}
}
