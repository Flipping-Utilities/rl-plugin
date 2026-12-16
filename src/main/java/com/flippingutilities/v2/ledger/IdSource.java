package com.flippingutilities.v2.ledger;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Ids of the transactions the engine writes (docs/v2/records.md §19, W2: "random vs deterministic"). Production uses
 * random UUIDs: transactions are create-only and sync merges several devices' journals, so ids must be unique
 * without coordination; restore reads stored ids and a rebuild maps recomputed transactions onto stored ones by
 * content. Tests use {@link #sequential} for readable, reproducible ids.
 */
@FunctionalInterface
public interface IdSource
{
	String next();

	static IdSource random()
	{
		return () -> UUID.randomUUID().toString();
	}

	static IdSource sequential(String prefix)
	{
		AtomicLong n = new AtomicLong();
		return () -> prefix + n.incrementAndGet();
	}
}
