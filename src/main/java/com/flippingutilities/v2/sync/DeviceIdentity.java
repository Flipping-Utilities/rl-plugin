package com.flippingutilities.v2.sync;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;

/**
 * The device id sync v2 holds account leases under (review B2). The plugin's install id lives in the plugin's folder
 * ({@code osrscloud.special}), and users copy that folder to a new PC to bring their 1.x history along, or restore it
 * from a backup: two PCs would then share one id, and the site would let both write the same account at once.
 *
 * <p>So the lease identity is the install id bound to the machine: a name-based UUID of the install id and a
 * fingerprint of this computer and OS user (host name, Linux machine id, OS, user name and home folder). Nothing is
 * stored: the same install on the same machine gets the same id at every start (a crash keeps its lease), a copy on
 * another machine gets another one, and two RuneLite clients of one machine share it (only the one writing the profile
 * syncs). The fingerprint never leaves this computer: only the derived UUID is sent.</p>
 *
 * <p>Limit: two machines with the same host name, OS user and home folder (a cloned disk image or VM that kept its
 * name) still collide. Renaming a computer changes its id once; the old lease then expires after its TTL.</p>
 */
@Slf4j
public final class DeviceIdentity
{
	private static volatile String machine;

	private DeviceIdentity()
	{
	}

	/** The lease identity of this install on this machine; null when there is no install id. */
	public static String of(String installId)
	{
		return of(installId, machine());
	}

	/** The lease identity of an install on a machine (fingerprint as {@link #machine()} computes it; tests). */
	public static String of(String installId, String machineFingerprint)
	{
		if (installId == null || installId.isEmpty())
		{
			return null;
		}
		return UUID.nameUUIDFromBytes(("sync-v2|" + installId + "|" + machineFingerprint).getBytes(StandardCharsets.UTF_8))
			.toString();
	}

	/** This machine's fingerprint, computed once. */
	public static String machine()
	{
		String m = machine;
		if (m == null)
		{
			m = String.join("|", hostName(), machineId(), System.getProperty("os.name", ""),
				System.getProperty("user.name", ""), System.getProperty("user.home", "")).toLowerCase(Locale.ROOT);
			machine = m;
		}
		return m;
	}

	private static String hostName()
	{
		String h = System.getenv("COMPUTERNAME");
		if (h == null || h.isEmpty())
		{
			h = System.getenv("HOSTNAME");
		}
		if (h == null || h.isEmpty())
		{
			h = firstLine(Paths.get("/etc/hostname"));
		}
		if (h == null || h.isEmpty())
		{
			try
			{
				h = InetAddress.getLocalHost().getHostName();
			}
			catch (IOException | RuntimeException e)
			{
				log.debug("no host name for the sync device id", e);
				h = "";
			}
		}
		return h;
	}

	/** The Linux machine id (systemd or dbus), or "". */
	private static String machineId()
	{
		String id = firstLine(Paths.get("/etc/machine-id"));
		if (id == null || id.isEmpty())
		{
			id = firstLine(Paths.get("/var/lib/dbus/machine-id"));
		}
		return id == null ? "" : id;
	}

	private static String firstLine(Path p)
	{
		try
		{
			if (!Files.isReadable(p))
			{
				return null;
			}
			for (String line : Files.readAllLines(p, StandardCharsets.UTF_8))
			{
				if (!line.trim().isEmpty())
				{
					return line.trim();
				}
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("couldn't read {}", p, e);
		}
		return null;
	}
}
