package com.flippingutilities.v2.storage.columns;

/**
 * The columns of a row group, in file order (docs/v2/storage.md, "Closed months"). Adding, removing or reordering one
 * changes the format: bump {@link MonthFile#VERSION}.
 */
enum Column
{
	/** One byte per row: {@link RowKind}. */
	KIND,
	/** Bytes of the row's line, newline included: the rows' offsets in the month's stream. */
	LENGTH,

	/** Per distinct uuid, in order of first use: its 14 random bytes. */
	UUID,
	/** Its bytes 6 and 8, which hold the version and variant bits and so compress a little. */
	UUID_6, UUID_8,
	/** Per distinct id: its prefix and whether its uuid is new ({@link Ids}). */
	ID,
	/** Per id reusing an earlier id's uuid (another prefix): how many uuids back. */
	ID_UUID,

	TRADE_FLAGS, TRADE_ID, TRADE_ITEM, TRADE_FILLED, TRADE_SPENT, TRADE_CREATED, TRADE_UPDATED, TRADE_ARRIVAL,
	TRADE_TOTAL, TRADE_PRICE, TRADE_SLOT, TRADE_STATE, TRADE_TICKS, TRADE_TEXT,

	FILL_FLAGS, FILL_ID, FILL_SEQ, FILL_ITEM, FILL_QTY, FILL_SPENT, FILL_FROM, FILL_TO, FILL_ARRIVAL, FILL_TEXT,

	TX_FLAGS, TX_ID, TX_TEXT, TX_LEGS, TX_REF, TX_SEQ, TX_FROM, TX_TO, TX_COST, TX_PROCEEDS, TX_TAX, TX_OTHER_COST, TX_RETAINED,
	TX_PROFIT, TX_CLOSED, TX_OPENED, TX_CREATED, TX_ARRIVAL, TX_LINK, TX_ITEMS,

	/** Per text row: its item count, then the items. */
	TEXT_ITEMS,
	/** Per text row: how many ids were taken out of the line; if any, how many ids other rows brought since the last such row, then each id. */
	TEXT_IDS,
	/** Per text row: the bytes before each id, then after the last one. */
	TEXT_LENGTHS,
	/** The lines without their ids. */
	TEXT
}
