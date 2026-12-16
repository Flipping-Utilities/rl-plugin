package com.flippingutilities.sync;

import lombok.Data;

/**
 * Pull position for one game, stored next to that game's history as {@value #FILE_NAME}.json.
 */
@Data
public class SyncCursor
{
	public static final String FILE_NAME = "sync-state.special";

	/** The site user the cursor belongs to; a different user starts from 0. */
	private String userId;
	/** Last pulled rev. */
	private long cursor;
}
