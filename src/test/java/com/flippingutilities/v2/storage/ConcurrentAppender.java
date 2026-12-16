package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.runelite.client.util.Filepath;

/**
 * Child process for {@link ConcurrencyTest}: a second client appending to an account it doesn't hold the lease of.
 * Args: accountsDir accountHash writerId count arrivedAtMs.
 */
public final class ConcurrentAppender
{
	private ConcurrentAppender()
	{
	}

	public static void main(String[] args) throws Exception
	{
		Filepath dir = Filepath.Unchecked.getRooted(Paths.get(args[0]));
		String hash = args[1];
		String writer = args[2];
		int count = Integer.parseInt(args[3]);
		long at = Long.parseLong(args[4]);
		Random rnd = new Random(writer.hashCode());
		try (AccountStore s = AccountStore.open(dir, hash, StoreOptions.builder().fsync(false).build()))
		{
			int n = 0;
			while (n < count)
			{
				int size = Math.min(count - n, 1 + rnd.nextInt(5));
				List<AccountStore.Append> batch = new ArrayList<>(size);
				for (int i = 0; i < size; i++, n++)
				{
					TradeRecord t = TradeRecord.builder().id(writer + "-" + n).itemId(100 + n % 13).buy(n % 2 == 0)
						.slot(1).offerPrice(10L).totalQty(1).filledQty(1).spent(10).state(TradeState.COMPLETE)
						.createdAt(at).updatedAt(at).source("plugin").build();
					batch.add(new AccountStore.Append(t, at, null));
				}
				s.appendBatch(batch);
			}
		}
		System.out.println("done " + writer);
	}
}
