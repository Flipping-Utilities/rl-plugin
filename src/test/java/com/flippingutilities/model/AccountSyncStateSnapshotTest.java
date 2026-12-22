package com.flippingutilities.model;

import org.junit.Test;

import static org.junit.Assert.*;

/** 2.0 serializes the sync outbox on its own thread: it gets a copy, never the set the client thread keeps changing. */
public class AccountSyncStateSnapshotTest
{
	@Test
	public void theSnapshotIsIndependentOfLaterChanges()
	{
		AccountSyncState live = new AccountSyncState();
		live.markDirty("a");
		OfferEvent deleted = new OfferEvent();
		deleted.setUuid("t");
		live.addTombstone(deleted);
		live.setBackfilledFor("user");

		AccountSyncState copy = live.snapshot();
		live.markDirty("b");
		live.getTombstones().clear();
		deleted.setNote("changed later");

		assertEquals(1, copy.getDirty().size());
		assertTrue(copy.getDirty().contains("a"));
		assertEquals(1, copy.getTombstones().size());
		assertNull(copy.getTombstones().get(0).getNote());
		assertEquals("user", copy.getBackfilledFor());
	}
}
