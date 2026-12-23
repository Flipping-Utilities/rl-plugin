package com.flippingutilities.itemview;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Value;

/**
 * How well a typed query fits an item's name, the way players type: part of the name, words in any order, no punctuation,
 * the short names of the game ("dscim", "bcp", "tbow"), and typos when nothing else fits. The same rules as the search on
 * prices.osrs.cloud (its {@code name-match.ts}), without the wiki's list of other names. Thread safe.
 */
public final class ItemMatch
{
	/** How a query matched, best first. */
	public enum Tier
	{
		/** The whole name. */
		EXACT,
		/** A whole nickname. */
		NICKNAME,
		/** Every typed word starts a word of the name. */
		WORDS,
		/** The start of each word run together: "dscim", "rcb". */
		SHORT,
		/** Somewhere inside a word. */
		INSIDE,
		/** A close spelling. */
		TYPO
	}

	/** Higher weights first inside a tier. */
	@Value
	public static class Fit
	{
		Tier tier;
		double weight;
	}

	/** What players call an item when its name doesn't say so. The starts of its words run together ("tbow") need no entry. */
	private static final Map<String, List<String>> NICKNAMES = new HashMap<>();
	/** Player words the start of a word doesn't explain. */
	private static final Map<String, String> WORDS = new HashMap<>();

	static
	{
		nickname("Toxic blowpipe (empty)", "bp", "blowpipe");
		nickname("Kraken tentacle", "tent whip");
		nickname("Prayer potion(4)", "ppot", "ppots");
		nickname("Old school bond", "bond");
		nickname("Steel cannonball", "cball", "cballs");
		nickname("Dragonfire shield", "dfs");
		nickname("Pegasian boots", "pegs");
		nickname("Dragon dagger(p++)", "dds");
		nickname("Staff of the dead", "sotd");
		nickname("Toxic staff (uncharged)", "tsotd");
		nickname("Voidwaker", "vw");
		WORDS.put("zerker", "berserker");
		WORDS.put("addy", "adamant");
		WORDS.put("zammy", "zamorak");
		WORDS.put("xbow", "crossbow");
		WORDS.put("cb", "crossbow");
		WORDS.put("gs", "godsword");
	}

	private static void nickname(String name, String... called)
	{
		NICKNAMES.put(name, Arrays.asList(called));
	}

	/** Second halves that get their own letter in short names: Rune cross|bow is "rcb". */
	private static final Pattern COMPOUND = Pattern.compile(
		"(\\p{L}{3,}?)(bow|pipe|body|legs|skirt|plate|hammer|sword|axe|shield|wand|bearer)");
	private static final List<String> SKIPPED = Arrays.asList("of", "the", "and");

	private final String text;
	private final String joined;
	private final String[] words;

	public ItemMatch(String query)
	{
		text = normal(query == null ? "" : query);
		joined = text.replace(" ", "");
		words = text.isEmpty() ? new String[0] : text.split(" ");
	}

	public boolean isEmpty()
	{
		return text.isEmpty();
	}

	/** Letters and digits typed. */
	public int length()
	{
		return joined.length();
	}

	/** Lower case, no apostrophes, everything else that isn't a letter or digit a space. */
	static String normal(String s)
	{
		StringBuilder sb = new StringBuilder(s.length());
		boolean gap = false;
		for (char c : s.toLowerCase(Locale.ROOT).toCharArray())
		{
			if (c == '\'' || c == '’' || c == '`')
			{
				continue;
			}
			if (Character.isLetterOrDigit(c) || c == '+')
			{
				if (gap && sb.length() > 0)
				{
					sb.append(' ');
				}
				gap = false;
				sb.append(c);
			}
			else
			{
				gap = true;
			}
		}
		return sb.toString();
	}

	/**
	 * The fit without typos, or null.
	 *
	 * @param traded gp of it traded a day, 0 when unknown: which of two equal matches people mean
	 */
	public Fit of(String name, double traded)
	{
		if (isEmpty())
		{
			return null;
		}
		String n = normal(name);
		String together = n.replace(" ", "");
		double busy = busy(traded);
		if (n.equals(text) || joined.length() > 3 && together.equals(joined))
		{
			return new Fit(Tier.EXACT, busy);
		}
		if (NICKNAMES.getOrDefault(name, Collections.emptyList()).contains(text))
		{
			return new Fit(Tier.NICKNAME, busy);
		}
		Double fit = words(n.split(" "));
		if (fit != null)
		{
			return new Fit(Tier.WORDS, busy + fit);
		}
		if (words.length == 1)
		{
			List<String> parts = parts(name);
			if (parts.size() > 1 && text.length() >= parts.size() && isShort(text, parts, 0, 0))
			{
				return new Fit(Tier.SHORT, busy);
			}
		}
		return joined.length() > 1 && together.contains(joined) ? new Fit(Tier.INSIDE, busy) : null;
	}

	private static double busy(double traded)
	{
		return Math.log10(1 + Math.max(0, traded));
	}

	/** Every typed word starts its own word of the name; null, or how neatly it fits (3 at best). */
	private Double words(String[] name)
	{
		if (words.length > name.length)
		{
			return null;
		}
		boolean[] used = new boolean[name.length];
		boolean whole = true;
		boolean inOrder = true;
		int first = -1;
		int last = -1;
		for (String typed : words)
		{
			String other = WORDS.containsKey(typed) ? WORDS.get(typed)
				// "nats", "sharks": the names say one
				: typed.length() > 3 && typed.endsWith("s") ? typed.substring(0, typed.length() - 1) : null;
			int at = -1;
			for (int i = 0; i < name.length; i++)
			{
				if (used[i] || !name[i].startsWith(typed) && (other == null || !name[i].startsWith(other)))
				{
					continue;
				}
				at = at < 0 || name[i].equals(typed) ? i : at;
				if (name[i].equals(typed))
				{
					break;
				}
			}
			if (at < 0)
			{
				return null;
			}
			used[at] = true;
			whole &= name[at].equals(typed) || name[at].equals(other);
			inOrder &= last < 0 || at == last + 1;
			first = first < 0 ? at : first;
			last = at;
		}
		// "Dharok's helm 0" has a word nobody typed: Dharok's helm fits better
		return (whole ? 1.5 : 0) + (inOrder ? 0.5 : 0) + (first == 0 && inOrder ? 1 : 0) - (name.length - words.length) * 0.4;
	}

	/** The words of a name cut where a short name cuts them: "rune", "cross", "bow". */
	private static List<String> parts(String name)
	{
		// what follows a bracket is a dose, a charge or a colour: nobody abbreviates it
		int bracket = name.indexOf('(');
		List<String> out = new ArrayList<>();
		for (String w : normal(bracket < 0 ? name : name.substring(0, bracket)).split(" "))
		{
			if (SKIPPED.contains(w) || w.isEmpty())
			{
				continue;
			}
			Matcher m = COMPOUND.matcher(w);
			if (m.matches())
			{
				out.add(m.group(1));
				out.add(m.group(2));
			}
			else
			{
				out.add(w);
			}
		}
		return out;
	}

	/** Whether the letters are the starts of all the parts, one after the other. */
	private static boolean isShort(String letters, List<String> parts, int part, int at)
	{
		if (part == parts.size())
		{
			return at == letters.length();
		}
		String p = parts.get(part);
		for (int n = 1; at + n <= letters.length() && n <= p.length(); n++)
		{
			if (letters.charAt(at + n - 1) != p.charAt(n - 1))
			{
				return false;
			}
			if (isShort(letters, parts, part + 1, at + n))
			{
				return true;
			}
		}
		return false;
	}

	/** Typing mistakes allowed in a word: none in a very short one, one in a short one, else two. */
	private static int allowed(String word)
	{
		return word.length() < 3 ? 0 : word.length() < 6 ? 1 : 2;
	}

	/**
	 * Edits between the query and the name, every typed word against its own word of the name; null when that takes too many:
	 * more than three in ten letters is another word, not a typo. Also null for one to three letters, where it is noise.
	 */
	public Double typo(String name)
	{
		String[] of = normal(name).split(" ");
		if (joined.length() < 4 || words.length > of.length)
		{
			return null;
		}
		boolean[] used = new boolean[of.length];
		double total = 0;
		for (String typed : words)
		{
			int max = allowed(typed);
			double best = Double.POSITIVE_INFINITY;
			int at = -1;
			for (int i = 0; i < of.length; i++)
			{
				double cost = used[i] ? Double.POSITIVE_INFINITY : max > 0 ? edits(typed, of[i], max)
					: of[i].startsWith(typed) ? 0 : Double.POSITIVE_INFINITY;
				if (cost < best)
				{
					best = cost;
					at = i;
				}
			}
			if (at < 0)
			{
				return null;
			}
			used[at] = true;
			total += best;
		}
		return total <= joined.length() * 0.3 ? total : null;
	}

	/** Where a close spelling goes: "pyer logs" is Pyre logs before Redwood pyre logs, which has a word nobody typed. */
	public Fit typoFit(String name, double traded, double edits)
	{
		return new Fit(Tier.TYPO, busy(traded) - edits * 6 - (normal(name).split(" ").length - words.length) * 4);
	}

	/**
	 * Edits (a letter added, missing, wrong or two swapped) between what was typed and a word, or the start of it. A start
	 * costs half an edit more, so "natrue" prefers "nature" to "natural".
	 */
	private static double edits(String typed, String word, int max)
	{
		int n = word.length();
		if (typed.length() > n + max)
		{
			return Double.POSITIVE_INFINITY;
		}
		int[] before = new int[n + 1];
		int[] prev = new int[n + 1];
		for (int j = 0; j <= n; j++)
		{
			prev[j] = j;
		}
		for (int i = 1; i <= typed.length(); i++)
		{
			int[] row = new int[n + 1];
			row[0] = i;
			int low = i;
			for (int j = 1; j <= n; j++)
			{
				boolean same = typed.charAt(i - 1) == word.charAt(j - 1);
				int cost = Math.min(Math.min(prev[j], row[j - 1]) + 1, prev[j - 1] + (same ? 0 : 1));
				if (i > 1 && j > 1 && typed.charAt(i - 1) == word.charAt(j - 2) && typed.charAt(i - 2) == word.charAt(j - 1))
				{
					cost = Math.min(cost, before[j - 2] + 1);
				}
				row[j] = cost;
				low = Math.min(low, cost);
			}
			if (low > max)
			{
				return Double.POSITIVE_INFINITY;
			}
			before = prev;
			prev = row;
		}
		double cost = prev[n] <= max ? prev[n] : Double.POSITIVE_INFINITY;
		// only a start about as long as what was typed: "wip" isn't a misspelt "w"
		for (int j = Math.max(2, typed.length() - 1); j < n; j++)
		{
			cost = prev[j] <= max ? Math.min(cost, prev[j] + 0.5) : cost;
		}
		// people rarely get the first letter wrong
		return typed.charAt(0) == word.charAt(0) ? cost : cost + 0.75;
	}
}
