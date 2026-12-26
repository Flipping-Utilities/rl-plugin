package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.v2.storage.export.RollingBackups;
import com.flippingutilities.v2.storage.ProfileStore;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipException;
import lombok.Value;
import net.runelite.client.util.Filepath;

/** What an account's v1 history is read from: the file itself, or its compressed copy ({@link V1Archive}). */
@Value
public class V1Source
{
	/** The v1 file name the account is linked to ({@code <rsn>.json}), whichever of the two is read. */
	String name;
	Filepath file;
	/** 1.x's ids of orders that 2.0 has under another one ({@link V1Sync#orderIds}): read as that. */
	Map<String, String> orderIds;
	/** Orders of the file that aren't this account's ({@link LeftOutTrades}), by the id the file has or 2.0's: read as if they weren't there. */
	Set<String> leftOut;
	/** When 2.0 heard of an order (its id there), where that was later than the order itself ({@link #withArrivals}). */
	Map<String, Long> arrivals;
	/** The account's own file, when this one is one it took over since ({@code V2Runtime.claim}); null otherwise. */
	V1Source own;

	public V1Source(String name, Filepath file)
	{
		this(name, file, Collections.emptyMap(), Collections.emptySet(), Collections.emptyMap(), null);
	}

	private V1Source(String name, Filepath file, Map<String, String> orderIds, Set<String> leftOut, Map<String, Long> arrivals, V1Source own)
	{
		this.name = name;
		this.file = file;
		this.orderIds = orderIds;
		this.leftOut = leftOut;
		this.arrivals = arrivals;
		this.own = own;
	}

	public V1Source withOrderIds(Map<String, String> ids)
	{
		return new V1Source(name, file, ids, leftOut, arrivals, own);
	}

	/** Those of the account's own file too. */
	public V1Source withArrivals(Map<String, Long> at)
	{
		return new V1Source(name, file, orderIds, leftOut, at, own == null ? null : own.withArrivals(at));
	}

	long arrival(String id, long itself)
	{
		return Math.max(itself, arrivals.getOrDefault(id, itself));
	}

	/** Both files are the account's history then. Reads both: an offer can have another id in each (old versions wrote none). */
	public V1Source withOwn(V1Source own) throws IOException
	{
		Map<String, String> ids = new HashMap<>(orderIds);
		V1BackupFile.sameOrders(this, own).forEach((id, there) -> ids.put(id, own.orderIds.getOrDefault(there, there)));
		return new V1Source(name, file, ids, leftOut, arrivals, own);
	}

	/** The files to read, the account's own one first. */
	List<V1Source> files()
	{
		return own == null ? Collections.singletonList(this) : Arrays.asList(own, this);
	}

	/**
	 * A few of the file's trades of different items: 2.0's id of each to its item. From all over it, first the items at the end: 1.x puts a
	 * new item at the front, so another copy of the file can have others there.
	 */
	public Map<String, Integer> someTrades(int most) throws IOException
	{
		List<Map.Entry<String, Integer>> all = new ArrayList<>();
		try (InputStream in = open())
		{
			V1Reader.read(in, (itemId, name, by, offers) ->
			{
				if (!offers.isEmpty())
				{
					rename(offers.get(0), itemId);
					all.add(new java.util.AbstractMap.SimpleEntry<>(V1Mapping.tradeId(offers.get(0), itemId), itemId));
				}
			});
		}
		Map<String, Integer> out = new java.util.LinkedHashMap<>();
		int ofTheEnd = Math.min(most / 2, all.size()), rest = all.size() - ofTheEnd, spread = Math.min(most - ofTheEnd, rest);
		for (int i = 1; i <= ofTheEnd; i++)
		{
			out.put(all.get(all.size() - i).getKey(), all.get(all.size() - i).getValue());
		}
		for (int i = 0; i < spread; i++)
		{
			Map.Entry<String, Integer> t = all.get((int) ((long) i * rest / spread));
			out.put(t.getKey(), t.getValue());
		}
		return out;
	}

	/**
	 * 2.0's id of every trade of the file.
	 *
	 * @param out   gets them, of a damaged file those before the damage
	 * @param names gets the names 1.x wrote to its items ({@link #names})
	 */
	public void allTrades(java.util.Set<String> out, java.util.Set<String> names) throws IOException
	{
		try (InputStream in = open())
		{
			V1Reader.read(in, (itemId, name, by, offers) ->
			{
				add(names, by);
				offers.forEach(o ->
				{
					rename(o, itemId);
					out.add(V1Mapping.tradeId(o, itemId));
				});
			});
		}
	}

	/** The account names under which 1.x first saw the items of the file: one, or a few after a rename. */
	public java.util.Set<String> names() throws IOException
	{
		java.util.Set<String> out = new java.util.TreeSet<>();
		try (InputStream in = open())
		{
			V1Reader.read(in, (itemId, name, by, offers) -> add(out, by));
		}
		return out;
	}

	private static void add(java.util.Set<String> names, String by)
	{
		if (by != null && !by.isEmpty() && names.size() < 50)
		{
			names.add(by);
		}
	}

	/** @param ids see {@link LeftOutTrades} */
	public V1Source without(Set<String> ids)
	{
		return ids.isEmpty() ? this : new V1Source(name, file, orderIds, ids, arrivals, own);
	}

	/** The offers of an item that are read, with the ids they are read under. */
	List<V1Offer> read(int itemId, List<V1Offer> offers)
	{
		List<V1Offer> out = offers;
		if (!leftOut.isEmpty())
		{
			out = new ArrayList<>(offers);
			out.removeIf(o ->
			{
				String id = V1Mapping.tradeId(o, o.itemId != 0 ? o.itemId : itemId);
				return leftOut.contains(id) || leftOut.contains(orderIds.getOrDefault(id, id));
			});
		}
		out.forEach(o -> rename(o, itemId));
		return out;
	}

	void rename(V1Offer o, int itemId)
	{
		String id = orderIds.isEmpty() ? null : orderIds.get(V1Mapping.tradeId(o, itemId));
		if (id != null)
		{
			o.uuid = id;
		}
	}

	/** Its orders under the ids the file has, and how many units of each it knows. */
	public Map<String, Long> orders() throws IOException
	{
		Map<String, Long> out = new HashMap<>();
		try (InputStream in = open())
		{
			V1Reader.read(in, (itemId, by, flipper, offers) ->
			{
				for (V1Offer o : offers)
				{
					out.merge(V1Mapping.tradeId(o, o.itemId != 0 ? o.itemId : itemId), o.filled, Math::max);
				}
			});
		}
		catch (RuntimeException e)
		{
			throw new IOException(name + " can't be read", e);
		}
		return out;
	}

	/** The file as it is at the game root. */
	public static V1Source file(ProfileStore profile, String name)
	{
		return new V1Source(name, profile.gameRoot().joinSegment(name));
	}

	/** The 1.x bytes, uncompressed. */
	public InputStream open() throws IOException
	{
		if (!file.getFileName().endsWith(".gz"))
		{
			return RollingBackups.open(file);
		}
		try
		{
			return new Unpacked(RollingBackups.open(file));
		}
		catch (ZipException | EOFException e)
		{
			throw damaged(e);
		}
	}

	/** SHA-256 of the 1.x bytes. */
	public String sha256() throws IOException
	{
		try (InputStream in = open())
		{
			return V1Converter.sha256(in);
		}
	}

	private static IOException damaged(IOException e)
	{
		return new IOException("The compressed copy of the 1.x file is damaged", e);
	}

	/** Says what an unpacker's message means. */
	private static final class Unpacked extends FilterInputStream
	{
		Unpacked(InputStream in)
		{
			super(in);
		}

		@Override
		public int read() throws IOException
		{
			try
			{
				return super.read();
			}
			catch (ZipException | EOFException e)
			{
				throw damaged(e);
			}
		}

		@Override
		public int read(byte[] b, int off, int len) throws IOException
		{
			try
			{
				return super.read(b, off, len);
			}
			catch (ZipException | EOFException e)
			{
				throw damaged(e);
			}
		}
	}
}
