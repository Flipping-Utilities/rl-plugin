package com.flippingutilities.v2.ingame;

import com.flippingutilities.model.Option;

import java.util.ArrayList;
import java.util.List;

/**
 * Migrates saved offer options to 2.0. Pure, so it is tested on its own; {@code AccountWideData.setDefaults} calls
 * it on every load (it is idempotent).
 * <ul>
 *     <li>1.x "insta buy" / "insta sell" options came from margin checks, which 2.0 removes: they become "wiki buy" /
 *     "wiki sell" (same price side: insta buy was the high, like wiki buy) and the caller shows a one-time notice.
 *     The even older "marg sell" / "marg buy" names map the same way.</li>
 *     <li>Options without a key code get one from their legacy letter, so 1.x hotkeys keep working, now matched by
 *     key code.</li>
 *     <li>Once per profile, the new 2.0 sources (undercut, break-even, cost + %, held, max affordable) are added with
 *     a default key when that key is free in that editor; nothing a user set up is changed or removed.</li>
 * </ul>
 */
public final class OptionMigration
{
	public static final class Result
	{
		public boolean changed;
		/** Options that used to read margin-check prices (for the one-time notice). */
		public final List<Option> migratedInsta = new ArrayList<>();
		public final List<Option> added = new ArrayList<>();
	}

	private OptionMigration()
	{
	}

	/** The option set of a new profile (2.0 defaults; keys shown on the chips). */
	public static List<Option> defaults()
	{
		List<Option> o = new ArrayList<>();
		o.add(new Option("o", Option.UNDERCUT, "+0", false));
		o.add(new Option("p", Option.WIKI_BUY, "+0", false));
		o.add(new Option("n", Option.WIKI_SELL, "+0", false));
		o.add(new Option("e", Option.BREAK_EVEN, "+0", false));
		o.add(new Option("t", Option.COST_PLUS, "+0", false));
		o.add(new Option("l", Option.LAST_SELL, "+0", false));
		o.add(new Option("u", Option.LAST_BUY, "+0", false));

		o.add(new Option("h", Option.HELD, "+0", true));
		o.add(new Option("l", Option.REMAINING_LIMIT, "+0", true));
		o.add(new Option("a", Option.MAX_AFFORDABLE, "+0", true));
		o.add(new Option("p", Option.GE_LIMIT, "+0", true));
		return o;
	}

	/** New 2.0 sources added once to existing profiles, with the key they get when it is free. */
	static List<Option> additions()
	{
		List<Option> o = new ArrayList<>();
		o.add(new Option("i", Option.UNDERCUT, "+0", false));
		o.add(new Option("e", Option.BREAK_EVEN, "+0", false));
		o.add(new Option("t", Option.COST_PLUS, "+0", false));
		o.add(new Option("h", Option.HELD, "+0", true));
		o.add(new Option("a", Option.MAX_AFFORDABLE, "+0", true));
		return o;
	}

	/**
	 * @param addNewSources true until the profile got the 2.0 additions once (the caller persists the flag)
	 */
	public static Result migrate(List<Option> options, boolean addNewSources)
	{
		Result r = new Result();
		for (Option o : options)
		{
			if (o.getProperty() == null)
			{
				continue;
			}
			switch (o.getProperty())
			{
				case "marg sell":
				case Option.INSTA_BUY:
					o.setProperty(Option.WIKI_BUY);
					r.migratedInsta.add(o);
					r.changed = true;
					break;
				case "marg buy":
				case Option.INSTA_SELL:
					o.setProperty(Option.WIKI_SELL);
					r.migratedInsta.add(o);
					r.changed = true;
					break;
				default:
					break;
			}
			if (o.getKeyCode() == 0)
			{
				Hotkey legacy = Hotkey.fromLegacyKey(o.getKey());
				if (legacy != null)
				{
					o.setKeyCode(legacy.getKeyCode());
					o.setModifiers(legacy.getModifiers());
					r.changed = true;
				}
			}
			if (o.getModifier() == null || o.getModifier().isEmpty())
			{
				o.setModifier("+0");
				r.changed = true;
			}
		}

		if (addNewSources)
		{
			for (Option add : additions())
			{
				boolean hasSource = options.stream().anyMatch(o -> add.getProperty().equals(o.getProperty()));
				if (hasSource)
				{
					continue;
				}
				boolean keyTaken = options.stream().anyMatch(o -> o.isQuantityOption() == add.isQuantityOption()
					&& o.getKeyCode() == add.getKeyCode() && o.getModifiers() == add.getModifiers());
				if (keyTaken)
				{
					add.setHotkey(null);
				}
				options.add(add);
				r.added.add(add);
				r.changed = true;
			}
		}
		return r;
	}

	/** The one-time chat notice for migrated insta options, or null when nothing was migrated. */
	public static String noticeFor(List<Option> migrated)
	{
		if (migrated.isEmpty())
		{
			return null;
		}
		StringBuilder keys = new StringBuilder();
		for (Option o : migrated)
		{
			Hotkey h = o.hotkey();
			if (h != null)
			{
				if (keys.length() > 0)
				{
					keys.append(", ");
				}
				keys.append(h.label());
			}
		}
		return "Margin checks are gone in 2.0, so your \"insta buy/sell\" hotkeys"
			+ (keys.length() > 0 ? " (" + keys + ")" : "")
			+ " now use the wiki prices. The offer screen shows every option with its value.";
	}
}
