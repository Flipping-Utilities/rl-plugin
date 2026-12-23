package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.v2.storage.export.RollingBackups;
import com.flippingutilities.v2.storage.ProfileStore;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.Map;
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

	public V1Source(String name, Filepath file)
	{
		this(name, file, Collections.emptyMap());
	}

	private V1Source(String name, Filepath file, Map<String, String> orderIds)
	{
		this.name = name;
		this.file = file;
		this.orderIds = orderIds;
	}

	public V1Source withOrderIds(Map<String, String> ids)
	{
		return new V1Source(name, file, ids);
	}

	void rename(V1Offer o)
	{
		String id = o.uuid == null ? null : orderIds.get(o.uuid);
		if (id != null)
		{
			o.uuid = id;
		}
	}

	/** The file as it is at the game root. */
	public static V1Source file(ProfileStore profile, String name)
	{
		return new V1Source(name, profile.gameRoot().joinSegment(name));
	}

	/** The 1.x bytes, uncompressed. */
	public InputStream open() throws IOException
	{
		return RollingBackups.open(file);
	}

	/** SHA-256 of the 1.x bytes. */
	public String sha256() throws IOException
	{
		try (InputStream in = open())
		{
			return V1Converter.sha256(in);
		}
	}
}
