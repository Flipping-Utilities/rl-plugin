package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.Rule;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/** The torn-tail policy every line file shares (journals, inboxes, profile.jsonl). */
public class JournalFileTest
{
	@Rule
	public final TempDirs tempDirs = new TempDirs();

	private final AtomicLong clock = new AtomicLong(T0);

	/** A file inside a rooted folder, as the stores hand them over. */
	private static Filepath fp(Path f)
	{
		return Filepath.Unchecked.getRooted(f.getParent()).joinSegment(f.getFileName().toString());
	}

	private static List<Path> torn(Path dir, String file) throws Exception
	{
		try (Stream<Path> s = Files.list(dir))
		{
			return s.filter(p -> p.getFileName().toString().startsWith(file + AccountStore.TORN_SUFFIX))
				.sorted().collect(Collectors.toList());
		}
	}

	@Test
	public void aWholeRecordWithoutItsNewlineIsKept() throws Exception
	{
		Path dir = path(tempRoot("jf-whole"));
		Path f = dir.resolve("x.jsonl");
		Files.write(f, "{\"k\":\"h\"}\n{\"k\":\"t\",\"id\":\"a\"}".getBytes(StandardCharsets.UTF_8));
		assertEquals(JournalFile.Tail.COMPLETED, JournalFile.repairTail(fp(f), 1));
		assertEquals("{\"k\":\"h\"}\n{\"k\":\"t\",\"id\":\"a\"}\n", new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
		assertTrue(torn(dir, "x.jsonl").isEmpty());
		assertEquals(JournalFile.Tail.CLEAN, JournalFile.repairTail(fp(f), 1));
	}

	@Test
	public void aCutRecordIsSavedWholeThenCut() throws Exception
	{
		Path dir = path(tempRoot("jf-cut"));
		Path f = dir.resolve("x.jsonl");
		byte[] head = "{\"k\":\"h\"}\n".getBytes(StandardCharsets.UTF_8);
		byte[] frag = "{\"k\":\"t\",\"id\":\"a".getBytes(StandardCharsets.UTF_8);
		Files.write(f, concat(head, frag));
		assertEquals(JournalFile.Tail.CUT, JournalFile.repairTail(fp(f), 7));
		assertArrayEquals(head, Files.readAllBytes(f));
		List<Path> t = torn(dir, "x.jsonl");
		assertEquals(Collections.singletonList(dir.resolve("x.jsonl" + AccountStore.TORN_SUFFIX + 7)), t);
		assertArrayEquals(frag, Files.readAllBytes(t.get(0)));

		// the same clock again (tests, a fast second crash): a second copy, the first one kept
		Files.write(f, frag, StandardOpenOption.APPEND);
		assertEquals(JournalFile.Tail.CUT, JournalFile.repairTail(fp(f), 7));
		assertEquals(2, torn(dir, "x.jsonl").size());
	}

	/** The copy used to be one read into a buffer capped at 16 MB (1 MB for the inbox): the rest was cut unsaved. */
	@Test
	public void aFragmentOfAnySizeIsCopiedInFull() throws Exception
	{
		Path dir = path(tempRoot("jf-big"));
		Path f = dir.resolve("inbox-0.jsonl");
		byte[] head = "{\"r\":[]}\n".getBytes(StandardCharsets.UTF_8);
		byte[] frag = new byte[JournalFile.MAX_LINE_CHECK + 3 * 65536 + 17];
		for (int i = 0; i < frag.length; i++)
		{
			frag[i] = (byte) ('a' + i % 26);
		}
		frag[0] = '{';
		Files.write(f, concat(head, frag));
		assertEquals(JournalFile.Tail.CUT, JournalFile.repairTail(fp(f), 1));
		assertArrayEquals(head, Files.readAllBytes(f));
		assertArrayEquals(frag, Files.readAllBytes(torn(dir, "inbox-0.jsonl").get(0)));

		byte[] mid = Arrays.copyOf(frag, (1 << 20) + 5);
		Files.write(f, mid, StandardOpenOption.APPEND);
		assertEquals(JournalFile.Tail.CUT, JournalFile.repairTail(fp(f), 2));
		assertArrayEquals(mid, Files.readAllBytes(dir.resolve("inbox-0.jsonl" + AccountStore.TORN_SUFFIX + 2)));
	}

	@Test
	public void aFileWithoutAnyNewline() throws Exception
	{
		Path dir = path(tempRoot("jf-none"));
		Path f = dir.resolve("x.jsonl");
		Files.write(f, "{\"k\":\"h\"".getBytes(StandardCharsets.UTF_8));
		assertEquals(JournalFile.Tail.CUT, JournalFile.repairTail(fp(f), 1));
		assertEquals(0, Files.size(f));
		assertEquals(JournalFile.Tail.CLEAN, JournalFile.repairTail(fp(dir.resolve("missing")), 1));
	}

	@Test
	public void onlyACompleteObjectCountsAsWhole()
	{
		assertTrue(JournalFile.isWholeObject("{\"k\":\"t\",\"a\":[1,{\"b\":2}]}"));
		assertFalse(JournalFile.isWholeObject("{\"k\":\"t\",\"a\":[1,{\"b\":2}]"));
		assertFalse(JournalFile.isWholeObject("{\"k\":\"t\",\"a\":\"}"));
		assertFalse(JournalFile.isWholeObject("{\"k\":1}{"));
		assertFalse(JournalFile.isWholeObject("{\"k\":1}}"));
		assertFalse(JournalFile.isWholeObject("[1]"));
		assertFalse(JournalFile.isWholeObject("\u0000\u0000"));
		assertFalse(JournalFile.isWholeObject(""));
	}

	@Test
	public void anAccountJournalKeepsAWholeLastRecordThatLostItsNewline() throws Exception
	{
		Filepath root = tempRoot("jf-account");
		Path journal;
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			s.append(flipOf("a", 4151, T0));
			journal = path(s.directory()).resolve(Months.plainName(YearMonth.of(2026, 1)));
		}
		byte[] whole = Files.readAllBytes(journal);
		Files.write(journal, Arrays.copyOf(whole, whole.length - 1)); // the crash ate only the newline
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			assertEquals(1, s.health().get(StorageHealth.Event.TORN_TAIL_REPAIRED));
			assertEquals("nothing cut", 5, s.loadMonth(YearMonth.of(2026, 1)).size());
			assertArrayEquals(whole, Files.readAllBytes(journal));
			assertTrue(torn(path(s.directory()), journal.getFileName().toString()).isEmpty());
		}
	}

	@Test
	public void anInboxKeepsAWholeBatchThatLostItsNewline() throws Exception
	{
		Filepath root = tempRoot("jf-inbox");
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquirePlayer());
			Inbox in = new Inbox(s);
			in.append(Collections.singletonList(new AccountStore.Append(trade("a", 100, true, 1, 10, T0), T0, null)));
			Path seg = path(s.directory()).resolve(Inbox.name(0));
			byte[] whole = Files.readAllBytes(seg);
			Files.write(seg, Arrays.copyOf(whole, whole.length - 1));
			assertTrue("readers stop before it", in.read(in.readAck(), 10).isEmpty());

			s.releasePlayer();
			assertTrue(s.tryAcquirePlayer());
			Inbox next = new Inbox(s);
			next.append(Collections.singletonList(new AccountStore.Append(trade("b", 100, true, 1, 10, T0 + 1), T0 + 1, null)));
			List<String> ids = new ArrayList<>();
			for (AccountStore.Append a : next.pending())
			{
				ids.add(((com.flippingutilities.v2.model.TradeRecord) a.getRecord()).getId());
			}
			assertEquals(Arrays.asList("a", "b"), ids);
			assertTrue(torn(path(s.directory()), Inbox.name(0)).isEmpty());
		}
	}

	/** profile.jsonl used to get a newline after any fragment, leaving a malformed line in it for good. */
	@Test
	public void theProfileJournalRepairsItsTailLikeTheOthers() throws Exception
	{
		Filepath root = tempRoot("jf-profile");
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			p.appendProfile(Collections.singletonList(group("g1")), new long[]{T0});
		}
		Path f = path(root).resolve(ProfileStore.ACCOUNTS_DIR).resolve(ProfileStore.PROFILE_JOURNAL);
		Files.write(f, "{\"k\":\"grp\",\"id\":\"half".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			p.appendProfile(Collections.singletonList(group("g2")), new long[]{T0 + 1});
			List<LedgerRecord> loaded = new ArrayList<>();
			p.loadProfile((pos, at, r) -> loaded.add(r));
			assertEquals(2, loaded.size());
			assertEquals(0, p.profileHealth().get(StorageHealth.Event.MALFORMED_LINE));
			assertEquals(1, p.profileHealth().get(StorageHealth.Event.TORN_TAIL_REPAIRED));
			assertEquals(1, torn(f.getParent(), ProfileStore.PROFILE_JOURNAL).size());

			// a whole record that lost its newline stays, and the next one isn't glued to it
			byte[] all = Files.readAllBytes(f);
			Files.write(f, Arrays.copyOf(all, all.length - 1));
			assertEquals(1, p.mergeProfileLines(Collections.singletonList(
				new String(Arrays.copyOf(all, all.length - 1), StandardCharsets.UTF_8).split("\n")[1].replace("g1", "g3"))));
			loaded.clear();
			p.loadProfile((pos, at, r) -> loaded.add(r));
			assertEquals(3, loaded.size());
			assertEquals(0, p.profileHealth().get(StorageHealth.Event.MALFORMED_LINE));
		}
	}

	private static GroupRecord group(String id)
	{
		return GroupRecord.builder().id(id).name(id).member("a1").member("a2").modifiedAt(T0).build();
	}

	private static byte[] concat(byte[] a, byte[] b)
	{
		byte[] out = Arrays.copyOf(a, a.length + b.length);
		System.arraycopy(b, 0, out, a.length, b.length);
		return out;
	}
}
