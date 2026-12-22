package com.flippingutilities.v2.recipes;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads catalog.json straight into {@link PackedRecipes}, one recipe at a time, so loading it doesn't first build every
 * recipe as objects. Values are read as Gson would read them into fields (a missing or null field keeps its default, a
 * number may be written as text), and each recipe passes {@link CatalogRecipe#problems()} or is left out.
 */
final class CatalogReader
{
	int format;
	String game;
	int version;
	String builtAt;
	String hash;
	Map<String, String> aliases;
	List<PotionDoses> potions;
	/** Null when the file has none (or only invalid ones: then {@link #listed} is above 0). */
	PackedRecipes recipes;
	/** Entries in the file's recipe list, invalid ones too. */
	int listed;
	final List<String> problems = new ArrayList<>();

	private final Gson gson;
	private final JsonReader in;
	/** Amounts by their text: a few dozen different ones, each read hundreds of times. */
	private final Map<String, Qty> amounts = new HashMap<>();

	// the recipe being read
	private int[] itemIds = new int[2 * CatalogRecipe.MAX_COMPONENTS];
	private Qty[] qtys = new Qty[2 * CatalogRecipe.MAX_COMPONENTS];
	private boolean[] byproducts = new boolean[2 * CatalogRecipe.MAX_COMPONENTS];

	private CatalogReader(Gson gson, Reader json)
	{
		this.gson = gson;
		this.in = new JsonReader(json);
		in.setLenient(true); // as Gson.fromJson(String) reads
	}

	/** @throws RecipeCatalog.CatalogException when the text isn't a catalog; an empty text gives null */
	static CatalogReader read(Gson gson, Reader json) throws RecipeCatalog.CatalogException
	{
		CatalogReader r = new CatalogReader(gson, json);
		boolean started = false;
		try
		{
			JsonToken first = r.in.peek();
			started = true;
			if (first == JsonToken.NULL)
			{
				return null;
			}
			r.file();
			if (r.in.peek() != JsonToken.END_DOCUMENT)
			{
				throw new RecipeCatalog.CatalogException("not a recipe catalog: text after the end");
			}
			return r;
		}
		catch (java.io.EOFException e)
		{
			if (!started)
			{
				return null;
			}
			throw new RecipeCatalog.CatalogException("not a recipe catalog: " + e.getMessage());
		}
		catch (IOException | JsonParseException | IllegalStateException | NumberFormatException e)
		{
			throw new RecipeCatalog.CatalogException("not a recipe catalog: " + e.getMessage());
		}
	}

	private void file() throws IOException
	{
		in.beginObject();
		while (in.hasNext())
		{
			switch (in.nextName())
			{
				case "format":
					format = integer(format);
					break;
				case "game":
					game = text();
					break;
				case "version":
					version = integer(version);
					break;
				case "builtAt":
					builtAt = text();
					break;
				case "hash":
					hash = text();
					break;
				case "aliases":
					aliases = gson.getAdapter(new TypeToken<Map<String, String>>()
					{
					}).read(in);
					break;
				case "potions":
					potions = gson.getAdapter(new TypeToken<List<PotionDoses>>()
					{
					}).read(in);
					break;
				case "recipes":
					recipes();
					break;
				default:
					in.skipValue();
			}
		}
		in.endObject();
	}

	private void recipes() throws IOException
	{
		if (skipNull())
		{
			return;
		}
		PackedRecipes.Builder out = new PackedRecipes.Builder();
		in.beginArray();
		while (in.hasNext())
		{
			listed++;
			if (skipNull())
			{
				problems.add("null recipe");
			}
			else
			{
				recipe(out);
			}
		}
		in.endArray();
		recipes = out.size() == 0 ? null : out.build();
	}

	private void recipe(PackedRecipes.Builder out) throws IOException
	{
		String id = null;
		String name = null;
		String family = null;
		String note = null;
		boolean flexible = false;
		List<String> legacy = null;
		// inputs from the front; outputs after them (they may come first in the file)
		int[] inputs = {0, 0};
		int[] outputs = {0, 0};
		int n = 0;
		in.beginObject();
		while (in.hasNext())
		{
			switch (in.nextName())
			{
				case "id":
					id = text();
					break;
				case "name":
					name = text();
					break;
				case "family":
					family = text();
					break;
				case "note":
					note = text();
					break;
				case "flexible":
					flexible = bool();
					break;
				case "in":
					inputs[0] = n;
					n = inputs[1] = components(n);
					break;
				case "out":
					outputs[0] = n;
					n = outputs[1] = components(n);
					break;
				case "legacy":
					legacy = texts();
					break;
				default:
					in.skipValue();
			}
		}
		in.endObject();

		String problem = clearlyValid(id, name, inputs, outputs) ? null : problem(id, name, family, inputs, outputs);
		if (problem == null && out.hasId(id))
		{
			problem = "duplicate id " + id;
		}
		if (problem != null)
		{
			problems.add(problem);
			return;
		}
		for (int c = inputs[0]; c < inputs[1]; c++)
		{
			out.component(false, itemIds[c], qtys[c], byproducts[c]);
		}
		for (int c = outputs[0]; c < outputs[1]; c++)
		{
			out.component(true, itemIds[c], qtys[c], byproducts[c]);
		}
		out.add(id, name, family, flexible, note, legacy);
	}

	/** Reads a component list behind the {@code n} components read so far; returns where it ends. */
	private int components(int n) throws IOException
	{
		if (skipNull())
		{
			return n;
		}
		in.beginArray();
		while (in.hasNext())
		{
			if (n == itemIds.length)
			{
				itemIds = java.util.Arrays.copyOf(itemIds, n * 2);
				qtys = java.util.Arrays.copyOf(qtys, n * 2);
				byproducts = java.util.Arrays.copyOf(byproducts, n * 2);
			}
			itemIds[n] = 0;
			qtys[n] = null; // also what a null component is: a bad amount
			byproducts[n] = false;
			if (!skipNull())
			{
				in.beginObject();
				while (in.hasNext())
				{
					switch (in.nextName())
					{
						case "id":
							itemIds[n] = integer(itemIds[n]);
							break;
						case "q":
							qtys[n] = amount();
							break;
						case "byproduct":
							byproducts[n] = bool();
							break;
						default:
							in.skipValue();
					}
				}
				in.endObject();
			}
			n++;
		}
		in.endArray();
		return n;
	}

	/** Whole amounts within bounds and nothing odd: what almost every recipe is. The others get the full check. */
	private boolean clearlyValid(String id, String name, int[] inputs, int[] outputs)
	{
		if (id == null || id.isEmpty() || name == null || name.trim().isEmpty() || inputs[0] == inputs[1] || outputs[0] == outputs[1]
			|| inputs[1] - inputs[0] > CatalogRecipe.MAX_COMPONENTS || outputs[1] - outputs[0] > CatalogRecipe.MAX_COMPONENTS)
		{
			return false;
		}
		for (int c = inputs[0]; c < inputs[1]; c++)
		{
			if (!wholeAndInBounds(c) || byproducts[c])
			{
				return false;
			}
		}
		for (int c = outputs[0]; c < outputs[1]; c++)
		{
			if (!wholeAndInBounds(c) || byproducts[c])
			{
				return false;
			}
			for (int i = inputs[0]; i < inputs[1]; i++)
			{
				if (itemIds[i] == itemIds[c])
				{
					return false;
				}
			}
		}
		return true;
	}

	private boolean wholeAndInBounds(int c)
	{
		Qty q = qtys[c];
		return q != null && q.isInteger() && q.isPositive() && itemIds[c] >= 0 && itemIds[c] <= CatalogRecipe.MAX_ITEM_ID
			&& q.num() <= Math.min(CatalogRecipe.MAX_UNITS, CatalogRecipe.MAX_MULTIPLIER);
	}

	/** The first of {@link CatalogRecipe#problems()}, or null. */
	private String problem(String id, String name, String family, int[] inputs, int[] outputs)
	{
		List<String> p = new CatalogRecipe(id, name, family, list(inputs), list(outputs), false, null, null).problems();
		return p.isEmpty() ? null : p.get(0);
	}

	private List<RecipeComponent> list(int[] range)
	{
		List<RecipeComponent> out = new ArrayList<>(range[1] - range[0]);
		for (int c = range[0]; c < range[1]; c++)
		{
			out.add(new RecipeComponent(itemIds[c], qtys[c], byproducts[c]));
		}
		return out;
	}

	private boolean skipNull() throws IOException
	{
		if (in.peek() != JsonToken.NULL)
		{
			return false;
		}
		in.nextNull();
		return true;
	}

	private int integer(int otherwise) throws IOException
	{
		return skipNull() ? otherwise : in.nextInt();
	}

	private String text() throws IOException
	{
		return skipNull() ? null : in.peek() == JsonToken.BOOLEAN ? Boolean.toString(in.nextBoolean()) : in.nextString();
	}

	private boolean bool() throws IOException
	{
		return !skipNull() && (in.peek() == JsonToken.STRING ? Boolean.parseBoolean(in.nextString()) : in.nextBoolean());
	}

	private List<String> texts() throws IOException
	{
		if (skipNull())
		{
			return null;
		}
		List<String> out = new ArrayList<>(2);
		in.beginArray();
		while (in.hasNext())
		{
			out.add(text());
		}
		in.endArray();
		return out.isEmpty() ? Collections.emptyList() : out;
	}

	private Qty amount() throws IOException
	{
		if (skipNull())
		{
			return null;
		}
		String s = in.nextString();
		Qty q = amounts.get(s);
		if (q == null)
		{
			try
			{
				q = Qty.parse(s);
			}
			catch (ArithmeticException | IllegalArgumentException e)
			{
				throw new IOException("bad quantity " + s, e);
			}
			amounts.put(s, q);
		}
		return q;
	}
}
