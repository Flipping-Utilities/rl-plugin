package com.flippingutilities.v2.model;

/**
 * One record of the v2 ledger: a journal line, an account.json entry or a sync payload item. Every record is an
 * immutable value. Encoding: {@link RecordCodec}; spec: docs/v2/records.md.
 */
public interface LedgerRecord
{
	/** The {@code k} code of the record on the wire (see {@link Kinds}). */
	String kind();

	/**
	 * Keys this schema version doesn't know (written by a newer plugin), as a compact JSON object, or null. They are
	 * written back unchanged when the record is re-encoded.
	 */
	String getExtra();
}
