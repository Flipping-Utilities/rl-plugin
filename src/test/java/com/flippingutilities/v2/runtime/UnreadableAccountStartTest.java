package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.Assume;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** One account whose files can't be read: the other one starts and records, and the first is whole again afterwards. */
public class UnreadableAccountStartTest extends MultiClientFixture
{
	private static final String BAD = "9501";
	private static final String GOOD = "9502";

	private interface Break
	{
		AutoCloseable on(Path account) throws IOException;
	}

	private void run(Break how) throws Exception
	{
		String bad = seed(714, 60, BAD);
		String good = seed(715, 60, GOOD);
		Client w = client();
		awaitUpgraded(w, bad);
		awaitUpgraded(w, good);
		String badBefore = journal(w, BAD);
		close(w);
		// without the derived state the start reads every month, not only the last ones
		Files.delete(root.resolve("accounts").resolve(BAD).resolve("lots.json.gz"));

		try (AutoCloseable ignored = how.on(root.resolve("accounts").resolve(BAD)))
		{
			Client c = client();
			assertEquals(Collections.singleton(GOOD), accounts(c));
			observe(c, GOOD, "g");
			observe(c, BAD, "b");
			Client follower = client();
			assertEquals(Collections.singleton(GOOD), accounts(follower));
			settle();
			assertTrue("the other account records", journal(c, GOOD).contains("\"g\""));
			assertEquals(Collections.singleton(GOOD), accounts(c));
			close(follower);
			close(c);
		}

		Client d = client();
		assertEquals(new HashSet<>(Arrays.asList(BAD, GOOD)), accounts(d));
		settle();
		String now = journal(d, BAD);
		assertTrue("its history is what it was", now.startsWith(badBefore));
		assertTrue("the offer seen meanwhile waited", now.substring(badBefore.length()).contains("\"b\""));
	}

	private static Set<String> accounts(Client c)
	{
		return new HashSet<>(c.rt.upgradedAccounts());
	}

	private void observe(Client c, String account, String id)
	{
		TradeRecord t = trade(id, true, 3, 300, now.get());
		c.rt.observe(account, t, now.get(), now.get(), Quality.LIVE);
		c.rt.read(() -> null).join();
	}

	private static String journal(Client c, String account)
	{
		StringBuilder b = new StringBuilder();
		c.rt.read(() ->
		{
			c.rt.profile().account(account).loadAll(e -> b.append(com.flippingutilities.v2.model.RecordCodec.encode(e.getRecord())).append('\n'));
			return null;
		}).join();
		return b.toString();
	}

	/** Windows: another program locks a month (elsewhere such a lock doesn't stop reads: UnreadableAccountTest covers the engine). */
	@Test
	public void aLockedMonth() throws Exception
	{
		Assume.assumeTrue(File.separatorChar == '\\');
		run(account ->
		{
			Path month;
			try (Stream<Path> s = Files.list(account))
			{
				month = s.filter(p -> p.toString().endsWith(".col")).sorted().findFirst().get();
			}
			FileChannel ch = FileChannel.open(month, StandardOpenOption.READ, StandardOpenOption.WRITE);
			ch.lock();
			return ch;
		});
	}
}
