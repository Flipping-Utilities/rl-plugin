package com.flippingutilities.v2.model;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Builds records by reflection, so a new record class or field is covered by the tests using it without touching them:
 * {@link #full} sets every field to a distinct non-default value, {@link #random} leaves fields out and picks odd values.
 */
public final class RecordGen
{
	private static final String[] TEXTS = {"", " ", "hi", "a \"quoted\" \\ note", "tab\tand\r\nnewline", "\u0000\u0001\u001f",
		"été à Noël", "日本語", "😀 gp", "  ", "</script>='", "{\"k\":\"t\"}", "0", "null",
		"plugin", "fifo@1", "legacy@1", "decision:d-1", "xxxxxxxx-0000-4000-8000-000000000000", "7F1C2D3E-0000-4000-8000-000000000001"};
	private static final String[] EXTRAS = {"{\"est\":1}", "{\"est\":1}", "{\"est\":true}", "{\"est\":false}",
		"{\"zz\":{\"a\":[1,null,\"é\",-2.50]},\"zy\":null}", "{\"it2\":\"x\"}"};

	private final int variant;
	private final Random random;
	private final Set<String> without = new HashSet<>();
	private final List<String> ids = new ArrayList<>();
	private long next;

	private RecordGen(int variant, Random random)
	{
		this.variant = variant;
		this.random = random;
		this.next = variant == 0 ? 3 : 1_000_003;
	}

	/** Every field set, distinct per field; {@code variant} (0 or 1) picks one of two sets of values. */
	public static RecordGen full(int variant)
	{
		return new RecordGen(variant, null);
	}

	/** Fields present or not, values from ordinary to extreme, ids that come back in later records. */
	public static RecordGen random(Random random)
	{
		return new RecordGen(0, random);
	}

	/** Leaves these fields null or empty ({@code "TradeRecord.note"}). */
	public RecordGen without(String... fields)
	{
		without.addAll(Arrays.asList(fields));
		return this;
	}

	public LedgerRecord build(Class<?> c)
	{
		return (LedgerRecord) build(c, 0);
	}

	/** Every concrete {@link LedgerRecord} in this package, except {@link UnknownRecord} (kept verbatim). */
	public static List<Class<?>> recordClasses()
	{
		File dir;
		try
		{
			dir = new File(LedgerRecord.class.getResource("LedgerRecord.class").toURI()).getParentFile();
		}
		catch (URISyntaxException e)
		{
			throw new AssertionError(e);
		}
		String[] names = dir.list((d, n) -> n.endsWith(".class") && !n.contains("$"));
		assertTrue("no classes found in " + dir, names != null && names.length > 0);
		Arrays.sort(names);
		List<Class<?>> out = new ArrayList<>();
		for (String n : names)
		{
			Class<?> c;
			try
			{
				c = Class.forName(LedgerRecord.class.getPackage().getName() + "." + n.substring(0, n.length() - 6));
			}
			catch (ClassNotFoundException e)
			{
				throw new AssertionError(e);
			}
			if (LedgerRecord.class.isAssignableFrom(c) && !c.isInterface() && !Modifier.isAbstract(c.getModifiers())
				&& c != UnknownRecord.class)
			{
				out.add(c);
			}
		}
		return out;
	}

	static List<Field> fields(Class<?> c)
	{
		List<Field> out = new ArrayList<>();
		for (Field f : c.getDeclaredFields())
		{
			if (!Modifier.isStatic(f.getModifiers()) && !f.isSynthetic())
			{
				f.setAccessible(true);
				out.add(f);
			}
		}
		return out;
	}

	private Object build(Class<?> c, int depth)
	{
		List<Field> fs = fields(c);
		Constructor<?> ctor = null;
		for (Constructor<?> k : c.getDeclaredConstructors())
		{
			if (k.getParameterCount() == fs.size())
			{
				ctor = k;
			}
		}
		if (ctor == null)
		{
			throw new AssertionError("no all-fields constructor on " + c);
		}
		Object[] args = new Object[fs.size()];
		for (int i = 0; i < fs.size(); i++)
		{
			Field f = fs.get(i);
			assertEquals(c + " constructor order", f.getType(), ctor.getParameterTypes()[i]);
			args[i] = value(c, f.getName(), f.getGenericType(), depth);
		}
		try
		{
			ctor.setAccessible(true);
			return ctor.newInstance(args);
		}
		catch (ReflectiveOperationException e)
		{
			throw new AssertionError("can't build " + c, e);
		}
	}

	private Object value(Class<?> owner, String name, Type t, int depth)
	{
		boolean skip = without.contains(owner.getSimpleName() + "." + name);
		if (t instanceof ParameterizedType)
		{
			return skip ? Collections.emptyList() : list(owner, name, (ParameterizedType) t, depth);
		}
		Class<?> c = (Class<?>) t;
		if (!c.isPrimitive() && (skip || absent(name)))
		{
			return null;
		}
		if (c == int.class || c == Integer.class)
		{
			return random == null ? (int) next++ : anyInt();
		}
		if (c == long.class || c == Long.class)
		{
			// large enough to catch an int truncation
			return random == null ? 10_000_000_000L + next++ : anyLong();
		}
		if (c == boolean.class)
		{
			return random == null || random.nextInt(4) == 0;
		}
		if (c == Boolean.class)
		{
			return random == null ? variant == 0 : random.nextBoolean();
		}
		if (c == String.class)
		{
			return text(owner, name);
		}
		if (c.isEnum())
		{
			Object[] values = c.getEnumConstants();
			return values[random == null ? Math.max(0, values.length - 1 - variant) : random.nextInt(values.length)];
		}
		if (c.getName().startsWith("com.flippingutilities"))
		{
			return build(c, depth + 1);
		}
		throw new AssertionError("unsupported field type " + t + " on " + owner.getSimpleName() + "." + name);
	}

	private List<Object> list(Class<?> owner, String name, ParameterizedType p, int depth)
	{
		if (p.getRawType() != List.class)
		{
			throw new AssertionError("unsupported field type " + p + " on " + owner.getSimpleName() + "." + name);
		}
		Type e = p.getActualTypeArguments()[0];
		if (e == RecipeNode.class && depth >= 2)
		{
			return Collections.emptyList();
		}
		int n = random == null ? 2 : random.nextInt(4);
		List<Object> out = new ArrayList<>();
		for (int i = 0; i < n; i++)
		{
			Object v = value(owner, name, e, depth + 1);
			if (v != null)
			{
				out.add(v);
			}
		}
		return out;
	}

	/** Random records mostly keep the fields the codec requires, so that most lines decode. */
	private boolean absent(String name)
	{
		if (random == null)
		{
			return false;
		}
		boolean usuallyThere = name.endsWith("d") || Arrays.asList("ref", "type", "state", "method", "quality", "confidence", "key",
			"detector", "name").contains(name);
		return random.nextInt(100) < (usuallyThere ? 1 : name.equals("extra") ? 80 : 50);
	}

	private int anyInt()
	{
		switch (random.nextInt(8))
		{
			case 0:
				return 0;
			case 1:
				return -random.nextInt(1000);
			case 2:
				return random.nextInt();
			case 3:
				return Integer.MAX_VALUE;
			default:
				return random.nextInt(4) == 0 ? random.nextInt(30_000) : random.nextInt(5);
		}
	}

	private long anyLong()
	{
		switch (random.nextInt(60))
		{
			case 0:
				return 0;
			case 1:
				return random.nextLong();
			case 2:
				return random.nextBoolean() ? Long.MAX_VALUE : Long.MIN_VALUE;
			case 3:
				return -random.nextInt(100_000);
			default:
				return random.nextInt(3) == 0 ? random.nextInt(1000) : 1_768_003_200_000L + random.nextInt(2_000_000_000);
		}
	}

	private String text(Class<?> owner, String name)
	{
		if (random == null)
		{
			return name.equals("extra") ? "{\"zz" + owner.getSimpleName() + "\":" + next++ + "}" : name + "-" + next++;
		}
		if (name.equals("extra"))
		{
			return EXTRAS[random.nextInt(EXTRAS.length)];
		}
		int kind = random.nextInt(10);
		if (random.nextInt(20) == 0)
		{
			return TEXTS[random.nextInt(TEXTS.length)];
		}
		String id;
		if (ids.isEmpty() || kind < 5)
		{
			byte[] b = new byte[16];
			random.nextBytes(b);
			id = UUID.nameUUIDFromBytes(b).toString();
			ids.add(id);
		}
		else
		{
			id = ids.get(random.nextInt(ids.size()));
		}
		return kind < 8 ? id : "f:" + id + ":" + random.nextInt(3);
	}
}
