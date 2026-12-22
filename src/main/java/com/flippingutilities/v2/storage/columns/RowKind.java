package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.UnknownRecord;

/**
 * How a row is stored, and what it is to a read that needs only a part of the journal: a fact (trade, fill, movement), a
 * choice (account, policy, decision), or a result (transactions, voids, headers, everything else). A line the build that
 * closed the month didn't understand is kept apart: a newer one may, so every read gets it and decides from its text.
 */
final class RowKind
{
	static final int TRADE = 0, FILL = 1, TX = 2;
	/** Lines kept as text. */
	static final int TEXT_FACT = 3, TEXT_CHOICE = 4, TEXT_RESULT = 5, TEXT_NOT_UNDERSTOOD = 6;

	/** Bits of the classes a read asks for. */
	static final int FACTS = 1, CHOICES = 2, RESULTS = 4;
	static final int EVERYTHING = FACTS | CHOICES | RESULTS;

	private RowKind()
	{
	}

	/** Whether this build knows what the line says (null: it doesn't decode). */
	static boolean understood(LedgerRecord r)
	{
		return r != null && !(r instanceof UnknownRecord);
	}

	/** Class bit of a record (null: a line that doesn't decode). */
	static int classOf(LedgerRecord r)
	{
		if (r instanceof TradeRecord || r instanceof FillRecord || r instanceof MovementRecord)
		{
			return FACTS;
		}
		return r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof AccountRecord ? CHOICES : RESULTS;
	}

	static int textKind(LedgerRecord r)
	{
		if (!understood(r))
		{
			return TEXT_NOT_UNDERSTOOD;
		}
		int c = classOf(r);
		return c == FACTS ? TEXT_FACT : c == CHOICES ? TEXT_CHOICE : TEXT_RESULT;
	}

	static int classOfText(int kind)
	{
		return kind == TEXT_FACT ? FACTS : kind == TEXT_CHOICE ? CHOICES : RESULTS;
	}
}
