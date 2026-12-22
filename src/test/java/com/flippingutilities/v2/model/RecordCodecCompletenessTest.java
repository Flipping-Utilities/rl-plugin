package com.flippingutilities.v2.model;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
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
		for (Class<?> c : RecordGen.recordClasses())
		{
			for (int variant = 0; variant < 2; variant++)
			{
				LedgerRecord r = RecordGen.full(variant).build(c);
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
		for (Class<?> c : RecordGen.recordClasses())
		{
			kinds.add(RecordGen.full(0).build(c).kind());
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
		for (Field f : RecordGen.fields(a.getClass()))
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
}
