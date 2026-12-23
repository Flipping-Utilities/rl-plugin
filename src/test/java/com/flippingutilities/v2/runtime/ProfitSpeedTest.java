package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitBar;
import com.flippingutilities.v2.ui.model.ProfitRow;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.Assume;
import org.junit.Test;
import org.junit.experimental.categories.Category;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The Profit tab over the largest corpus history (about 180,000 offers): how long each period takes the first time and at
 * every refresh after it, and how long the thread that also records trades is held. Skipped without the corpus.
 */
@Category(SlowTests.class)
public class ProfitSpeedTest extends RuntimeFixture
{
	private static final String HASH = "31337";
	/** A refresh happens after every trade and every minute. */
	private static final long REFRESH_MS = 250;
	private static final long FIRST_MS = 2_500;

	@Test
	public void everyPeriodOfAVeryLargeHistory() throws Exception
	{
		Assume.assumeTrue("corpus not found", Files.isRegularFile(corpus().resolve("Novitas.json")));
		seed("Novitas");
		start();
		await("Novitas.json", x -> x.getState() == MigrationStatus.State.WAITING);
		rt.onLogin(HASH, "Novitas", now);
		await("Novitas.json", MigrationStatus::isUpgraded);
		LedgerSidebarSource s = new LedgerSidebarSource(() -> rt, new LedgerSidebarSource.Host()
		{
			@Override
			public Long hiddenBefore(String accountId)
			{
				return null;
			}

			@Override
			public ZoneId zone()
			{
				return ZoneId.of("America/Toronto");
			}

			@Override
			public boolean whatsNewSeen()
			{
				return true;
			}
		}, LedgerSidebarSource.NO_LIVE, new AccountDirectory(() -> rt), id -> "Item " + id);
		AccountScope scope = AccountScope.of(HASH);
		rt.read(() -> null).join();

		StringBuilder report = new StringBuilder();
		boolean ok = true;
		LocalDate today = LocalDate.of(2026, 12, 11);
		for (Period p : Arrays.asList(Period.TODAY, Period.THIS_WEEK, Period.of(Period.Kind.THIS_MONTH), Period.LAST_30D, Period.lastHours(36),
			Period.of(Period.Kind.THIS_YEAR), Period.lastHours(90 * 24), Period.ALL,
			Period.custom(today.minusYears(1).withDayOfMonth(15), today.minusMonths(6).withDayOfMonth(10)),
			Period.custom(LocalDate.of(2024, 3, 17), LocalDate.of(2024, 4, 9))))
		{
			long[] took = new long[4];
			long held = 0;
			ProfitSnapshot last = null;
			for (int i = 0; i < took.length; i++)
			{
				AtomicBoolean on = new AtomicBoolean(true);
				AtomicLong worst = new AtomicLong();
				Thread waiting = new Thread(() ->
				{
					while (on.get())
					{
						long w = System.nanoTime();
						rt.read(() -> null).join();
						worst.accumulateAndGet(System.nanoTime() - w, Math::max);
					}
				});
				waiting.start();
				long t = System.nanoTime();
				// a second later each time, as the sidebar asks
				last = s.profit(scope, p, now + i * 1000L);
				took[i] = (System.nanoTime() - t) / 1_000_000;
				on.set(false);
				waiting.join();
				held = Math.max(held, worst.get() / 1_000_000);
			}
			long again = Math.max(took[1], Math.max(took[2], took[3]));
			ok &= took[0] <= FIRST_MS && again <= REFRESH_MS;
			report.append(String.format("  %-28s first %5d ms, again %4d ms, a trade waits at most %5d ms; %,d gp, %,d flips, %d items, %d bars%n",
				p.phrase(), took[0], again, held, last.getProfit(), last.getFlips(), last.getItems().size(), last.getBars().size()));
			assertEquals(last.getProfit(), last.getBars().stream().mapToLong(ProfitBar::total).sum());
			assertEquals(last.getProfit(), Stream.concat(last.getItems().stream(), last.getRecipes().stream()).mapToLong(ProfitRow::getProfit).sum());
		}
		System.out.println("[profit] Novitas\n" + report);
		assertTrue("too slow:\n" + report, ok);
	}
}
