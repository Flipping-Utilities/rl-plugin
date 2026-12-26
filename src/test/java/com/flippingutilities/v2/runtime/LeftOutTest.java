package com.flippingutilities.v2.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import net.runelite.client.util.Filepath;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class LeftOutTest
{
	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	private LeftOut client() throws IOException
	{
		return new LeftOut(new ProfileStore(Filepath.Unchecked.getRooted(tmp.getRoot().toPath()), StoreOptions.builder().fsync(false).build()));
	}

	/** Each writes the whole file: neither may write over what the other one changed at the same moment. */
	@Test
	public void twoClientsAtOnce() throws Exception
	{
		LeftOut a = client(), b = client();
		CyclicBarrier both = new CyclicBarrier(2);
		for (int i = 0; i < 150; i++)
		{
			boolean off = i % 2 == 0;
			CompletableFuture<Void> x = CompletableFuture.runAsync(() -> press(a, "1", off, both)), y = CompletableFuture.runAsync(() -> press(b, "2", off, both));
			x.join();
			y.join();
			TreeSet<String> now = off ? new TreeSet<>(Arrays.asList("1", "2")) : new TreeSet<>();
			assertEquals("press " + i, now, client().refresh());
			assertEquals("press " + i, now, a.refresh());
			assertEquals("press " + i, now, b.refresh());
		}
	}

	private static void press(LeftOut l, String account, boolean off, CyclicBarrier both)
	{
		try
		{
			l.set(account, off);
			both.await();
			l.save();
		}
		catch (Exception e)
		{
			throw new IllegalStateException(e);
		}
	}

	/** A 1.x file that waits for a login keeps its switch, and isn't an account. */
	@Test
	public void aFileThatWaits() throws Exception
	{
		LeftOut a = client();
		a.set("Alt.json", true);
		a.set("1", true);
		a.save();
		LeftOut again = client();
		assertEquals(Collections.singleton("Alt.json"), again.files());
		assertEquals(Collections.singleton("1"), again.refresh());
		again.set("Alt.json", false);
		again.saveSoon();
		assertTrue(client().files().isEmpty());
		assertFalse(client().contains("Alt.json"));
	}
}
