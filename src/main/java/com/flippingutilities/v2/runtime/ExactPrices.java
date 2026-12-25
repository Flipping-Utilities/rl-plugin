package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.fills.EstimatedFills;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletionException;
import lombok.extern.slf4j.Slf4j;

/**
 * A client saw what an order really cost whose price was an estimate ({@link EstimatedFills}): the writer puts the exact fill in the place
 * of the estimated one. It has that one's arrival time, so everything is calculated as if it had been there from the start, on every PC:
 * the results made of these units are made again, and the choices about them stay.
 * <p>
 * The client's inbox has the correction until this is done, so a crash in between does it again: the exact line that is there already is
 * left, and the estimate goes.
 */
@Slf4j
final class ExactPrices
{
	/** Runs when the exact line is there and the estimate still counts. */
	static volatile Runnable betweenForTest;

	private ExactPrices()
	{
	}

	/** Takes the corrections out of a batch and applies them. Returns the rest. Ledger thread, writer only. */
	static List<AccountStore.Append> apply(V2Runtime runtime, String hash, List<AccountStore.Append> batch) throws IOException
	{
		List<AccountStore.Append> rest = new ArrayList<>(batch.size());
		boolean any = false;
		for (AccountStore.Append x : batch)
		{
			if (x.getRecord() instanceof FillRecord && EstimatedFills.isCorrection((FillRecord) x.getRecord()))
			{
				any |= correct(runtime, hash, (FillRecord) x.getRecord());
			}
			else
			{
				rest.add(x);
			}
		}
		if (any)
		{
			join(runtime.engine().settleRemote());
		}
		return rest;
	}

	/**
	 * The site refuses this fill, because the order's fills cost more than the order: puts the estimates right when they explain it
	 * ({@link EstimatedFills#tooHigh}). The items are calculated with the next settleRemote. Ledger thread, writer only.
	 */
	static boolean lower(V2Runtime runtime, String hash, FillRecord refused) throws IOException
	{
		Map<Integer, FillRecord> fills = new TreeMap<>();
		TradeRecord[] order = {null};
		runtime.ledgerStore().loadItem(hash, refused.getItemId(), s ->
		{
			if (s.getRecord() instanceof TradeRecord && ((TradeRecord) s.getRecord()).getId().equals(refused.getTradeId()))
			{
				order[0] = (TradeRecord) s.getRecord();
			}
			else if (s.getRecord() instanceof FillRecord && ((FillRecord) s.getRecord()).getTradeId().equals(refused.getTradeId()))
			{
				fills.putIfAbsent(((FillRecord) s.getRecord()).getSeq(), (FillRecord) s.getRecord());
			}
		});
		boolean any = false;
		for (FillRecord f : order[0] == null ? Collections.<FillRecord>emptyList() : EstimatedFills.tooHigh(fills.values(), order[0]))
		{
			any |= correct(runtime, hash, f);
		}
		return any;
	}

	private static boolean correct(V2Runtime runtime, String hash, FillRecord exact) throws IOException
	{
		StoredRecord[] estimate = {null};
		boolean[] done = {false};
		runtime.ledgerStore().loadItem(hash, exact.getItemId(), s ->
		{
			if (s.getRecord() instanceof FillRecord && ((FillRecord) s.getRecord()).ref().equals(exact.ref()))
			{
				if (EstimatedFills.isEstimate((FillRecord) s.getRecord()))
				{
					estimate[0] = estimate[0] == null ? s : estimate[0];
				}
				else
				{
					done[0] = true;
				}
			}
		});
		if (estimate[0] == null || !done[0] && !EstimatedFills.corrects((FillRecord) estimate[0].getRecord(), exact))
		{
			return false; // corrected already, here or by another PC
		}
		if (done[0])
		{
			join(runtime.engine().reloadLater(hash, Collections.singleton(exact.getItemId()), false));
		}
		else
		{
			join(runtime.engine().appendImported(hash, Collections.singletonList(
				StoredRecord.of(estimate[0].getArrivedAt(), estimate[0].getItems(), exact))));
			log.info("account {}: {} cost {}, not {}", hash, exact.ref(), exact.getSpent(), ((FillRecord) estimate[0].getRecord()).getSpent());
		}
		Runnable hook = betweenForTest;
		if (hook != null)
		{
			hook.run();
		}
		runtime.ledgerStore().markDead(hash, Collections.singleton(estimate[0].getPosition()));
		return true;
	}

	private static void join(java.util.concurrent.CompletableFuture<?> f) throws IOException
	{
		try
		{
			f.join();
		}
		catch (CompletionException e)
		{
			if (e.getCause() instanceof IOException)
			{
				throw (IOException) e.getCause();
			}
			throw e;
		}
	}
}
