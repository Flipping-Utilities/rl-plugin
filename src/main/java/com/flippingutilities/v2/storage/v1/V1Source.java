package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.v2.storage.export.RollingBackups;
import com.flippingutilities.v2.storage.ProfileStore;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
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
	/** Orders of the file that aren't this account's ({@link LeftOut}), by the id the file has: read as if they weren't there. */
	Set<String> leftOut;
	/** When 2.0 heard of an order (its id there), where that was later than the order itself ({@link #withArrivals}). */
	Map<String, Long> arrivals;

	public V1Source(String name, Filepath file)
	{
		this(name, file, Collections.emptyMap(), Collections.emptySet(), Collections.emptyMap());
	}

	private V1Source(String name, Filepath file, Map<String, String> orderIds, Set<String> leftOut, Map<String, Long> arrivals)
	{
		this.name = name;
		this.file = file;
		this.orderIds = orderIds;
		this.leftOut = leftOut;
		this.arrivals = arrivals;
	}

	public V1Source withOrderIds(Map<String, String> ids)
	{
		return new V1Source(name, file, ids, leftOut, arrivals);
	}

	public V1Source withArrivals(Map<String, Long> at)
	{
		return new V1Source(name, file, orderIds, leftOut, at);
	}

	long arrival(String id, long own)
	{
		return Math.max(own, arrivals.getOrDefault(id, own));
	}

	/** @param ids see {@link LeftOut} */
	public V1Source without(Set<String> ids)
	{
		return ids.isEmpty() ? this : new V1Source(name, file, orderIds, ids, arrivals);
	}

	/** The offers of an item that are read, with the ids they are read under. */
	List<V1Offer> read(int itemId, List<V1Offer> offers)
	{
		List<V1Offer> out = offers;
		if (!leftOut.isEmpty())
		{
			out = new ArrayList<>(offers);
			out.removeIf(o -> leftOut.contains(V1Mapping.tradeId(o, o.itemId != 0 ? o.itemId : itemId)));
		}
		for (V1Offer o : out)
		{
			String id = o.uuid == null ? null : orderIds.get(o.uuid);
			if (id != null)
			{
				o.uuid = id;
			}
		}
		return out;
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
