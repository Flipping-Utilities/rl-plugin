package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.GeImportSource;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * The GE history screen's source over a running ledger: the tab's entries are marked tracked by a multiset match
 * against the account's trades, the ticked untracked ones are written once (source "import"), and importing again, or
 * the same tab opened again, adds nothing.
 */
public class GeHistoryImporterTest extends MultiClientFixture
{
	/** Prices no fuzzed trade has, so the tab starts untracked. */
	private static final List<GeHistoryImporter.Entry> TAB = Arrays.asList(
		new GeHistoryImporter.Entry(4151, true, 1, 1_500_001),
		new GeHistoryImporter.Entry(4151, true, 1, 1_500_001),
		new GeHistoryImporter.Entry(560, false, 100, 201));

	private static long imported(Client c, String hash)
	{
		return c.rt.recentTrades(hash, 0).join().stream().filter(t -> V2Runtime.SOURCE_IMPORT.equals(t.getSource())).count();
	}

	@Test
	public void untrackedEntriesAreWrittenOnceAndThenShowAsTracked() throws Exception
	{
		String name = seed(331, 5, "9331");
		Client c = client();
		awaitUpgraded(c, name);
		GeHistoryImporter importer = new GeHistoryImporter(() -> c.rt, id -> "Item " + id, now::get);
		assertNull("nothing before the tab is opened", importer.tab());

		importer.captured("9331", name, TAB);
		GeImportSource.Snapshot s = importer.tab();
		assertNull(s.getUnavailable());
		assertEquals(name, s.getAccountName());
		assertEquals(3, s.untracked());
		assertEquals("Item 4151", s.getRows().get(0).getItemName());

		// one of the two whips ticked, and the runes
		ActionResult r = importer.importRows(s.getTabId(), new HashSet<>(Arrays.asList(0, 2)));
		assertTrue(r.getMessage(), r.isOk());
		assertEquals(2, imported(c, "9331"));
		c.rt.read(() -> null).join();
		List<Boolean> tracked = importer.tab().getRows().stream().map(GeImportSource.Row::isTracked).collect(Collectors.toList());
		assertEquals("the first copy of the whip is the tracked one", Arrays.asList(true, false, true), tracked);

		// a double click: nothing twice
		assertFalse(importer.importRows(s.getTabId(), new HashSet<>(Arrays.asList(0, 2))).isOk());
		assertEquals(2, imported(c, "9331"));

		// the same history opened again (new ids): the tracked ones still match by content, only the second whip is left
		importer.captured("9331", name, TAB);
		GeImportSource.Snapshot again = importer.tab();
		assertEquals(1, again.untracked());
		assertNotEquals("each opening is its own tab", s.getTabId(), again.getTabId());
		assertFalse("the old snapshot's indexes aren't applied to the new tab",
			importer.importRows(s.getTabId(), new HashSet<>(Arrays.asList(0, 1, 2))).isOk());
		assertEquals(2, imported(c, "9331"));
		assertTrue(importer.importRows(again.getTabId(), new HashSet<>(Arrays.asList(0, 1, 2))).isOk());
		assertEquals(3, imported(c, "9331"));
		c.rt.read(() -> null).join();
		assertEquals(0, importer.tab().untracked());
	}

	@Test
	public void anAccountNotRecordedHereCantImport() throws Exception
	{
		Client c = client();
		c.rt.ready().join();
		GeHistoryImporter importer = new GeHistoryImporter(() -> c.rt, id -> null, now::get);
		importer.captured("nobody", "Nobody", TAB);
		GeImportSource.Snapshot s = importer.tab();
		assertNotNull(s.getUnavailable());
		assertEquals("Item 560", s.getRows().get(2).getItemName());
		assertFalse(importer.importRows(s.getTabId(), Collections.singleton(0)).isOk());

		GeHistoryImporter off = new GeHistoryImporter(() -> null, id -> null, now::get);
		off.captured("9331", "Somebody", TAB);
		assertNotNull(off.tab().getUnavailable());
		assertFalse(off.importRows(off.tab().getTabId(), Collections.singleton(0)).isOk());
	}
}
