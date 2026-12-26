package com.flippingutilities.v2.ui.model;

import com.flippingutilities.v2.data.DataPeriod;
import com.flippingutilities.v2.storage.export.CsvExporter;
import net.runelite.client.util.Filepath;

/**
 * The files of the player's history: backups, spreadsheets, deleting, the 1.x file. Everything reads or writes files and
 * waits for the ledger: call it on the sidebar's threads, never on the EDT. What replaces or removes a history leaves a
 * backup and answers with an undo.
 */
public interface DataSource
{
	ActionResult NOT_AVAILABLE = ActionResult.failed("Not available");

	default DataSnapshot data(AccountScope scope)
	{
		return DataSnapshot.builder().build();
	}

	/** Every recorded account of the scope in one file. */
	default ActionResult backup(AccountScope scope, Filepath file)
	{
		return NOT_AVAILABLE;
	}

	/** What restoring a file would do; the whole file is read and checked. */
	default RestoreCheck check(String accountId, Filepath file)
	{
		return RestoreCheck.refused(NOT_AVAILABLE.getMessage());
	}

	/** Replaces the account's history with the backup's. */
	default ActionResult restore(String accountId, Filepath file)
	{
		return NOT_AVAILABLE;
	}

	default ActionResult spreadsheet(AccountScope scope, CsvExporter.Kind kind, DataPeriod period, Filepath file)
	{
		return NOT_AVAILABLE;
	}

	/** Takes the account's history off this computer. */
	default ActionResult delete(String accountId, boolean alsoV1File)
	{
		return NOT_AVAILABLE;
	}

	/** Takes a deleted account back ({@link DataSnapshot.Deleted#getKey()}). */
	default ActionResult bringBack(String key)
	{
		return NOT_AVAILABLE;
	}

	/** The packed 1.x file is a file again. */
	default ActionResult unpackV1(String accountId)
	{
		return NOT_AVAILABLE;
	}

	/** Writes the trades 2.0 recorded into the 1.x file, for a player who goes back to 1.x. */
	default ActionResult writeV1(String accountId)
	{
		return NOT_AVAILABLE;
	}

	/** The account's name changed since 1.x: the history saved under the old one becomes its own ({@link DataSnapshot.OldName#getFile()}). */
	default ActionResult takeOver(String accountId, String file)
	{
		return NOT_AVAILABLE;
	}

	/** What {@link #giveBack} would do. Reads the whole history. */
	default OldNameBack checkGiveBack(String accountId)
	{
		return OldNameBack.refused(NOT_AVAILABLE.getMessage());
	}

	/** That history wasn't this account's: it waits for its own login again. What the account traded stays. */
	default ActionResult giveBack(String accountId)
	{
		return NOT_AVAILABLE;
	}

	/** Every account without names, for the developers. */
	default ActionResult anonymousCopy(Filepath file)
	{
		return NOT_AVAILABLE;
	}

	DataSource NONE = new DataSource()
	{
	};
}
