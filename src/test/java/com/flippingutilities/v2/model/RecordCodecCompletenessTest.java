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
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import org.junit.Test;

/**
 * Every field of every record must survive encode then decode. The codec is written by hand twice per record (encoder
 * and decoder), so a field added to a record but forgotten on one side would silently be dropped from the journal. This
 * test builds each record by reflection with every field set to a non-default value (twice, with two different values,
 * so a field whose decode default happens to equal one of them is still caught) and names any field that changes.
 */
public class RecordCodecCompletenessTest
{
	@Test
	public void everyFieldOfEveryRecordRoundTrips()
	{
		List<String> problems = new ArrayList<>();
		for (Class<?> c : recordClasses())
		{
			for (int variant = 0; variant < 2; variant++)
			{
				LedgerRecord r = (LedgerRecord) new Gen(variant).build(c, 0);
				String line = RecordCodec.encode(r);
				LedgerRecord back;
				try
				{
					back = RecordCodec.decode(line);
				}
				catch (RuntimeException e)
				{
					problems.add(c.getSimpleName() + " variant " + variant + ": decode failed: " + e + " on " + line);
					continue;
				}
				if (!r.equals(back))
				{
					List<String> diffs = new ArrayList<>();
					diff(c.getSimpleName(), r, back, diffs);
					problems.add(c.getSimpleName() + " variant " + variant + " drops " + diffs + " (line " + line + ")");
				}
				else
				{
					assertEquals(line, RecordCodec.encode(back));
				}
			}
		}
		if (!problems.isEmpty())
		{
			fail(String.join("\n", problems));
		}
	}

	/** The generator must reach every record kind the codec knows, so a new record class is covered automatically. */
	@Test
	public void everyRecordKindIsGenerated()
	{
		TreeSet<String> kinds = new TreeSet<>();
		for (Class<?> c : recordClasses())
		{
			kinds.add(((LedgerRecord) new Gen(0).build(c, 0)).kind());
		}
		TreeSet<String> expected = new TreeSet<>();
		for (Field f : Kinds.class.getDeclaredFields())
		{
			if (Modifier.isStatic(f.getModifiers()) && f.getType() == String.class)
			{
				try
				{
					f.setAccessible(true);
					expected.add((String) f.get(null));
				}
				catch (IllegalAccessException e)
				{
					throw new AssertionError(e);
				}
			}
		}
		assertTrue("kinds " + expected + " vs generated " + kinds, kinds.containsAll(expected));
	}

	/** Every concrete {@link LedgerRecord} in this package, except {@link UnknownRecord} (kept verbatim). */
	private static List<Class<?>> recordClasses()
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

	private static List<Field> fields(Class<?> c)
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

	/** Names the fields (as paths) that differ between two values of the same class. */
	private static void diff(String path, Object a, Object b, List<String> out)
	{
		if (Objects.equals(a, b))
		{
			return;
		}
		if (a == null || b == null || a.getClass() != b.getClass() || !a.getClass().getName().startsWith("com.flippingutilities"))
		{
			if (a instanceof List && b instanceof List && ((List<?>) a).size() == ((List<?>) b).size())
			{
				for (int i = 0; i < ((List<?>) a).size(); i++)
				{
					diff(path + "[" + i + "]", ((List<?>) a).get(i), ((List<?>) b).get(i), out);
				}
				return;
			}
			out.add(path + " (" + a + " -> " + b + ")");
			return;
		}
		if (a.getClass().isEnum())
		{
			out.add(path + " (" + a + " -> " + b + ")");
			return;
		}
		for (Field f : fields(a.getClass()))
		{
			try
			{
				diff(path + "." + f.getName(), f.get(a), f.get(b), out);
			}
			catch (IllegalAccessException e)
			{
				throw new AssertionError(e);
			}
		}
	}

	/** Builds values with every field set, distinct per field; {@code variant} picks a second set of values. */
	private static final class Gen
	{
		private final int variant;
		private long next;

		Gen(int variant)
		{
			this.variant = variant;
			this.next = variant == 0 ? 3 : 1_000_003;
		}

		Object build(Class<?> c, int depth)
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
			if (t instanceof ParameterizedType)
			{
				ParameterizedType p = (ParameterizedType) t;
				if (p.getRawType() != List.class)
				{
					throw new AssertionError("unsupported field type " + t + " on " + owner.getSimpleName() + "." + name);
				}
				Type e = p.getActualTypeArguments()[0];
				if (e == RecipeNode.class && depth >= 2)
				{
					return Collections.emptyList();
				}
				List<Object> out = new ArrayList<>();
				out.add(value(owner, name, e, depth + 1));
				out.add(value(owner, name, e, depth + 1));
				return out;
			}
			Class<?> c = (Class<?>) t;
			if (c == int.class || c == Integer.class)
			{
				return (int) (next++);
			}
			if (c == long.class || c == Long.class)
			{
				// large enough to catch an int truncation
				return 10_000_000_000L + next++;
			}
			if (c == boolean.class)
			{
				return true;
			}
			if (c == Boolean.class)
			{
				return variant == 0;
			}
			if (c == String.class)
			{
				if (name.equals("extra"))
				{
					return "{\"zz" + owner.getSimpleName() + "\":" + next++ + "}";
				}
				return name + "-" + next++;
			}
			if (c.isEnum())
			{
				Object[] values = c.getEnumConstants();
				return values[Math.max(0, values.length - 1 - variant)];
			}
			if (c.getName().startsWith("com.flippingutilities"))
			{
				return build(c, depth + 1);
			}
			throw new AssertionError("unsupported field type " + t + " on " + owner.getSimpleName() + "." + name);
		}
	}
}
