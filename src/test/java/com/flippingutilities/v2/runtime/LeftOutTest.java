package com.flippingutilities.v2.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import java.io.IOException;
import java.util.Collections;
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

	/** Off, and on again while the first press is being written: the second one counts, here and in the file. */
	@Test
	public void pressedAgainDuringTheWrite() throws Exception
	{
		LeftOut a = client();
		a.set("1", true);
		a.beforeWriteForTest = () ->
		{
			a.beforeWriteForTest = () -> { };
			a.set("1", false);
		};
		a.saveSoon();
		assertFalse(a.contains("1"));
		a.save();
		assertFalse(a.contains("1"));
		assertFalse(client().contains("1"));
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
