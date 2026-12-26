package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.storage.JournalLines;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.Assert.*;

/**
 * Journal lines written as JSON text by hand, not through the codec, then changed as bytes: extreme and wrongly typed
 * numbers, escapes, lone surrogates, keys out of order, twice or missing, ids that only look like uuids, refs that only look
 * like a fill's, cut and garbled lines.
 */
public final class HandWrittenLines
{
	static final long[] EDGE = {0, 1, -1, 2, 127, 128, -128, 16383, 16384, Integer.MAX_VALUE, Integer.MIN_VALUE, 1L << 31, -(1L << 31) - 1,
		1L << 32, 1L << 53, (1L << 53) + 1, Long.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE - 1, Long.MIN_VALUE + 1, 1_639_072_800_000L,
		1_748_514_600_000L, 1_748_514_599_999L, 1_767_225_600_000L, 5_000_000};
	static final String BS = "\\";
	static final String[] STR = {"", " ", "a", "été", "日本語", new String(Character.toChars(0x1F600)), BS + "ud83d" + BS + "ude00", BS + "ud83d",
		BS + "udc00x", String.valueOf((char) 0xd83d), BS + "u0000", BS + "n", BS + "r" + BS + "n", BS + "\"", BS + BS, BS + "/", "/",
		"<b>&'=", BS + "u003cb" + BS + "u003e", String.valueOf((char) 0x2028), BS + "u2028", String.valueOf((char) 127), String.valueOf((char) 0xfeff),
		String.valueOf((char) 1), "\t", "e" + (char) 0x301, "f:", "f:x:0", "decision:", "decision:1", "fifo@1"};

	final Random r;
	final List<String> ids = new ArrayList<>();
	final List<String> refs = new ArrayList<>();

	HandWrittenLines(long seed)
	{
		r = new Random(seed);
	}

	public static HandWrittenLines with(long seed)
	{
		return new HandWrittenLines(seed);
	}

	String uuid()
	{
		return new UUID(r.nextLong(), r.nextLong()).toString();
	}

	String id()
	{
		if (!ids.isEmpty() && r.nextInt(3) > 0)
		{
			return ids.get(Math.max(0, ids.size() - 1 - r.nextInt(Math.min(ids.size(), 30))));
		}
		String s;
		String u = uuid();
		switch (r.nextInt(16))
		{
			case 0: s = u.toUpperCase(); break;
			case 1: s = u.substring(1); break;
			case 2: s = u + "0"; break;
			case 3: s = "lg-" + u; break;
			case 4: s = u.replace('-', '_'); break;
			case 5: s = u + u; break;
			case 6: s = str(); break;
			case 7: s = "rd-" + (ids.isEmpty() ? u : ids.get(r.nextInt(ids.size()))); break;
			case 8: s = "é" + u; break;
			case 9: s = u.substring(0, 35) + "G"; break;
			case 10: s = Integer.toString(r.nextInt(40)); break;
			case 11: s = "a:b:" + r.nextInt(3); break;
			default: s = u;
		}
		s = s.length() > 300 ? u : s;
		ids.add(s);
		return s;
	}

	String str()
	{
		return STR[r.nextInt(STR.length)];
	}

	String num()
	{
		switch (r.nextInt(12))
		{
			case 0: case 1: case 2: return Long.toString(EDGE[r.nextInt(EDGE.length)]);
			case 3: return Long.toString(r.nextLong());
			case 4:
				if (r.nextInt(6) == 0)
				{
					return new String[]{"1.0", "1e3", "-0", "01", "\"5\"", "null", "9223372036854775808", "1.5", "true", "NaN", "+1"}[r.nextInt(11)];
				}
				return "7";
			default: return Long.toString(r.nextInt(1000));
		}
	}

	String small()
	{
		return r.nextInt(8) == 0 ? num() : Integer.toString(r.nextInt(6));
	}

	String item()
	{
		return r.nextInt(10) == 0 ? num() : Integer.toString(550 + r.nextInt(8));
	}

	String time()
	{
		return r.nextInt(10) == 0 ? num() : Long.toString(1_767_225_600_000L + r.nextInt(1000));
	}

	String bool()
	{
		return r.nextInt(20) == 0 ? "1" : r.nextBoolean() ? "true" : "false";
	}

	String en(String... v)
	{
		return r.nextInt(25) == 0 ? "\"zz\"" : '"' + v[r.nextInt(v.length)] + '"';
	}

	/** Mostly in the codec's order, sometimes shuffled, sometimes a key twice or one missing. */
	String object(List<String[]> kv)
	{
		if (r.nextInt(12) == 0)
		{
			Collections.shuffle(kv.subList(r.nextInt(3) == 0 ? 0 : 1, kv.size()), r);
		}
		if (r.nextInt(15) == 0)
		{
			kv.add(kv.get(r.nextInt(kv.size())));
		}
		if (r.nextInt(15) == 0)
		{
			kv.remove(r.nextInt(kv.size()));
		}
		if (r.nextInt(15) == 0)
		{
			kv.add(new String[]{str(), num()});
		}
		String sep = r.nextInt(25) == 0 ? " ," : ",";
		StringBuilder b = new StringBuilder("{");
		for (String[] e : kv)
		{
			b.append(b.length() == 1 ? "" : sep).append('"').append(e[0]).append("\":").append(e[1]);
		}
		return b.append('}').toString();
	}

	void opt(List<String[]> o, String k, String v)
	{
		if (r.nextInt(3) == 0)
		{
			o.add(new String[]{k, v});
		}
	}

	void rare(List<String[]> o, String k, String v)
	{
		if (r.nextInt(14) == 0)
		{
			o.add(new String[]{k, v});
		}
	}

	void req(List<String[]> o, String k, String v)
	{
		o.add(new String[]{k, v});
	}

	String q(String s)
	{
		return '"' + s + '"';
	}

	void meta(List<String[]> o)
	{
		rare(o, "@s", r.nextInt(5) == 0 ? "2" : "1");
		opt(o, "@a", time());
		if (r.nextInt(3) == 0)
		{
			req(o, "@i", new String[]{"[]", "[" + item() + "]", "[560,561]", "[561,560]", "[560,560]", "[-5,3,2147483647]",
				"[-2147483648,2147483647]", "[0]"}[r.nextInt(8)]);
		}
	}

	String line()
	{
		List<String[]> o = new ArrayList<>();
		switch (r.nextInt(14))
		{
			case 0: case 1: case 2:
				req(o, "k", q("t")); req(o, "i", q(id())); opt(o, "ac", q("123")); req(o, "it", item()); req(o, "b", bool());
				opt(o, "sl", small()); opt(o, "p", num()); req(o, "q", num()); req(o, "f", small()); req(o, "sp", num());
				req(o, "st", en(STATES)); req(o, "c", time()); req(o, "u", time()); opt(o, "tk", small());
				opt(o, "src", q(r.nextBoolean() ? "plugin" : str())); rare(o, "n", q(str())); rare(o, "x", bool()); rare(o, "del", bool());
				rare(o, "pl", en("flip", "personal")); rare(o, "mt", time()); rare(o, "sa", q(id())); rare(o, "est", small());
				meta(o);
				break;
			case 3: case 4: case 5: case 6:
			{
				String id = id();
				String s = small();
				refs.add("f:" + id + ":" + s);
				req(o, "k", q("f")); req(o, "t", q(id)); req(o, "s", s); opt(o, "ac", q("123")); req(o, "it", item()); req(o, "b", bool());
				req(o, "q", r.nextInt(3) == 0 ? num() : small()); req(o, "sp", num()); req(o, "a0", time()); opt(o, "a1", time());
				req(o, "ql", en("live", "offline", "legacy")); rare(o, "est", small());
				meta(o);
				break;
			}
			case 7: case 8: case 9: case 10:
				req(o, "k", q("x")); req(o, "i", q(id())); opt(o, "ac", q("123")); rare(o, "g", q(str())); req(o, "ty", en(KINDS));
				rare(o, "st", en("awaiting_rebuy", "closed")); req(o, "m", en(METHODS)); rare(o, "pl", en("personal", "flip"));
				req(o, "in", legs()); req(o, "out", legs()); rare(o, "mk", legs()); opt(o, "c", num()); opt(o, "pr", num()); opt(o, "tx", num());
				rare(o, "oc", num()); rare(o, "rt", num()); opt(o, "pf", num()); opt(o, "oa", time()); req(o, "a", time());
				rare(o, "wm", en("close", "loss")); rare(o, "why", q(str())); rare(o, "pm", en("none")); rare(o, "uv", num());
				opt(o, "pv", q(r.nextBoolean() ? "decision:" + id() : r.nextBoolean() ? "fifo@1" : str())); rare(o, "sup", q(id()));
				rare(o, "n", q(str())); opt(o, "cr", time());
				meta(o);
				break;
			case 11:
				req(o, "k", q("d")); req(o, "i", q("rd-" + id())); req(o, "ty", en(DECISIONS)); opt(o, "it", item()); opt(o, "t", q(id()));
				opt(o, "a", time());
				meta(o);
				break;
			case 12:
				req(o, "k", q("xv")); req(o, "i", q(id())); req(o, "a", time()); opt(o, "why", q(str()));
				meta(o);
				break;
			default:
				return new String[]{"", "\r", " ", "{}", "[]", "null", "{\"k\":null}", "{\"k\":\"zz\",\"i\":\"" + uuid() + "\"}",
					uuid() + uuid() + "-" + uuid(), "{\"k\":\"m\",\"i\":\"" + id() + "\",\"it\":560,\"q\":5,\"ty\":\"opening\",\"a\":5}",
					"{\"k\":\"acct\",\"i\":\"123\",\"names\":[[\"A\",1]],\"fz\":" + num() + "}",
					"{\"k\":\"pol\",\"i\":\"" + id() + "\",\"ty\":\"x\",\"it\":560}"}[r.nextInt(12)];
		}
		return object(o);
	}

	static String[] wires(com.flippingutilities.v2.model.WireEnum[] v)
	{
		return Arrays.stream(v).map(com.flippingutilities.v2.model.WireEnum::wire).toArray(String[]::new);
	}

	static final String[] STATES = wires(com.flippingutilities.v2.model.TradeState.values());
	static final String[] KINDS = wires(com.flippingutilities.v2.model.TxKind.values());
	static final String[] METHODS = wires(com.flippingutilities.v2.model.Method.values());
	static final String[] DECISIONS = wires(com.flippingutilities.v2.model.DecisionType.values());

	String legs()
	{
		StringBuilder b = new StringBuilder("[");
		for (int n = r.nextInt(5) == 0 ? r.nextInt(20) : r.nextInt(3); n > 0; n--)
		{
			String ref = !refs.isEmpty() && r.nextInt(4) > 0 ? refs.get(Math.max(0, refs.size() - 1 - r.nextInt(Math.min(refs.size(), 20))))
				: new String[]{"m:" + id(), "f:" + id() + ":00", "f:" + id() + ":-1", "f:" + id() + ":1234567890", "f:", "f:5", "f::5", ":", "",
					"f:" + id() + ":" + r.nextInt(3), "f:" + id() + ":+1", "f:" + id() + ":" + (char) 0x663}[r.nextInt(12)];
			b.append(b.length() == 1 ? "" : ",").append("[\"").append(ref).append("\",").append(small()).append(',').append(small()).append(']');
		}
		return b.append(']').toString();
	}

	byte[] bytes(String s)
	{
		byte[] b = s.getBytes(StandardCharsets.UTF_8);
		if (r.nextInt(25) == 0 && b.length > 0)
		{
			for (int n = 1 + r.nextInt(3); n > 0; n--)
			{
				int at = r.nextInt(b.length);
				switch (r.nextInt(4))
				{
					case 0:
						b[at] = (byte) r.nextInt(256);
						break;
					case 1:
						b = Arrays.copyOf(b, Math.max(1, at));
						break;
					case 2:
						byte[] c = new byte[b.length + 1];
						System.arraycopy(b, 0, c, 0, at);
						c[at] = (byte) (0x80 + r.nextInt(128));
						System.arraycopy(b, at, c, at + 1, b.length - at);
						b = c;
						break;
					default:
						b[at] ^= 0x20;
				}
			}
			for (int i = 0; i < b.length; i++)
			{
				if (b[i] == '\n')
				{
					b[i] = 'n';
				}
			}
		}
		if (r.nextInt(60) == 0)
		{
			b = Arrays.copyOf(b, b.length + 1);
			b[b.length - 1] = '\r';
		}
		return b;
	}

	public byte[] journal(int n)
	{
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		for (int i = 0; i < n; i++)
		{
			byte[] b = bytes(line());
			if (r.nextInt(3000) == 0)
			{
				b = new byte[300_000];
				r.nextBytes(b);
				for (int k = 0; k < b.length; k++)
				{
					b[k] = b[k] == '\n' ? 0 : b[k];
				}
			}
			out.write(b, 0, b.length);
			out.write('\n');
		}
		return out.toByteArray();
	}

	static JournalLines.Decoded decode(long off, String l)
	{
		try
		{
			return JournalLines.decode(l, 7);
		}
		catch (RuntimeException e)
		{
			return null;
		}
	}

	static final class L
	{
		long off;
		byte[] b;
		JournalLines.Decoded d;
	}

	static List<L> parse(byte[] t)
	{
		List<L> out = new ArrayList<>();
		int s = 0;
		for (int i = 0; i < t.length; i++)
		{
			if (t[i] == '\n')
			{
				L l = new L();
				l.off = s;
				l.b = Arrays.copyOfRange(t, s, i);
				int e = i > s && t[i - 1] == '\r' ? i - 1 : i;
				l.d = e == s ? null : decode(0, new String(t, s, e - s, StandardCharsets.UTF_8));
				out.add(l);
				s = i + 1;
			}
		}
		return out;
	}
}
