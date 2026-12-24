package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementKind;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.PolicyType;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.ProducedMode;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.Rule;
import com.flippingutilities.v2.model.WriteoffMode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Everything the player can choose stays when an account's history is made anew: every kind of choice, about trades of long ago and
 * of now, whatever the engine still has in memory. Several name a trade or a fill only, not its item, as the pages write them.
 */
public class ChoicesStayTest extends MultiClientFixture
{
	private static final String A = "9851";
	private static final String B = "9852";
	private static final long DAY = 86_400_000L;
	private static final String NAME = "Chooser";

	/** With 1.x's results kept, nothing can be chosen about the units they used. The last one was undone. */
	private static final List<String> ON_OLD_UNITS = Arrays.asList("old-move", "old-writeoff", "old-transfer", "old-produced", "old-made",
		"old-reverse", "old-undone");

	/** Trades by what they are for: "old delete sold" -> its id. */
	private final Map<String, String> ids = new HashMap<>();
	/** Choices that can't be made. */
	private final List<String> refused = new ArrayList<>();

	/** A year ago in 1.x, and yesterday in 2.0: the same trades of each kind. */
	private Client account() throws Exception
	{
		long end = now.get();
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.CLASSIC, root, GSON);
		x.startEmpty(NAME);
		now.set(end - 400 * DAY);
		trades("old", (what, i, buy, qty, each) -> ids.put(what, x.place(i, buy, qty, each, qty, now.addAndGet(60_000)).uuids.iterator().next()));
		now.set(end - DAY);
		x.logout();
		seed(5, 6, B);
		Client w = client();
		w.rt.onLogin(A, NAME, now.addAndGet(60_000));
		awaitUpgraded(w, NAME);
		await("the other one", () -> w.rt.upgraded(B));
		trades("new", (what, i, buy, qty, each) ->
		{
			ids.put(what, what.replace(' ', '-'));
			long at = now.addAndGet(60_000);
			w.rt.observe(A, trade(what.replace(' ', '-'), buy, qty, qty * each, at).toBuilder().itemId(i).build(), at, at, Quality.LIVE).join();
		});
		w.rt.onLogout(A);
		settle();
		return w;
	}

	private interface Trades
	{
		void add(String what, int item, boolean buy, int qty, long each) throws Exception;
	}

	private void trades(String age, Trades t) throws Exception
	{
		int base = age.equals("old") ? 5000 : 6000;
		String[] pairs = {"delete", "back", "pool", "move", "writeoff", "transfer", "rematch", "policy", "rule", "dismiss"};
		for (int k = 0; k < pairs.length; k++)
		{
			t.add(age + ' ' + pairs[k] + " bought", base + k, true, 10, 1_000 + k);
			t.add(age + ' ' + pairs[k] + " sold", base + k, false, 4, 1_200 + k);
		}
		// sales nothing was bought for
		t.add(age + " produced sold", base + 20, false, 3, 700);
		t.add(age + " cost sold", base + 21, false, 3, 700);
		// made from a part
		t.add(age + " part bought", base + 22, true, 5, 300);
		t.add(age + " made sold", base + 23, false, 2, 900);
		// sold before it was bought back
		t.add(age + " reverse bought", base + 24, true, 1, 50_000);
		t.add(age + " reverse sold", base + 24, false, 1, 60_000);
		t.add(age + " reverse again", base + 24, true, 1, 55_000);
	}

	private String fill(String what)
	{
		return "f:" + ids.get(what) + ":0";
	}

	/** Makes every choice there is, as the pages do. */
	private void choose(Client w, String age) throws Exception
	{
		int base = age.equals("old") ? 5000 : 6000;
		decide(w, age, "delete", base, d -> d.op(DecisionOp.DELETE_TRADE).tradeId(ids.get(age + " delete sold")));
		decide(w, age, "back-1", base + 1, d -> d.op(DecisionOp.DELETE_TRADE).tradeId(ids.get(age + " back sold")));
		decide(w, age, "back-2", base + 1, d -> d.op(DecisionOp.INCLUDE_TRADE).tradeId(ids.get(age + " back sold")));
		decide(w, age, "back-3", base + 1, d -> d.op(DecisionOp.DELETE_TRADE).tradeId(ids.get(age + " back bought")));
		decide(w, age, "pool", base + 2, d -> d.op(DecisionOp.POOL_TRADE).tradeId(ids.get(age + " pool bought")).pool(Pool.MERCH));
		decide(w, age, "move", base + 3, d -> d.op(DecisionOp.MOVE).ref(fill(age + " move bought")).from(6L).to(9L).pool(Pool.PERSONAL));
		decide(w, age, "writeoff", base + 4, d -> d.op(DecisionOp.WRITEOFF).ref(fill(age + " writeoff bought")).from(5L).to(8L)
			.writeoffMode(WriteoffMode.LOSS).reason("used"));
		decide(w, age, "transfer", base + 5, d -> d.op(DecisionOp.TRANSFER).ref(fill(age + " transfer bought")).from(4L).to(7L).toAccount(B));
		decide(w, age, "rematch", base + 6, d -> d.op(DecisionOp.REMATCH).itemId(base + 6).since(0L));
		decide(w, age, "dismiss", base + 9, d -> d.type(DecisionType.DISMISS).op(DecisionOp.NONE).key("held|" + age));
		decide(w, age, "produced", base + 20, d -> d.type(DecisionType.ANSWER).op(DecisionOp.PRODUCED).key("nb|" + age)
			.ref(fill(age + " produced sold")).from(0L).to(3L).producedMode(ProducedMode.ZERO));
		MovementRecord cost = MovementRecord.builder().id(age + "-cost").account(A).itemId(base + 21).qty(3).value(1_500L).type(MovementKind.OPENING)
			.at(w.rt.read(() -> orderTime(w, ids.get(age + " cost sold")) - 1).join()).origin(Origin.USER).modifiedAt(now.addAndGet(1_000)).build();
		w.rt.engine().append(A, Arrays.asList((LedgerRecord) cost)).join();
		decide(w, age, "cost", base + 21, d -> d.type(DecisionType.ANSWER).op(DecisionOp.NONE).key("cost|" + age).addRef("m:" + age + "-cost"));
		RecipeNode tree = RecipeNode.builder().itemId(base + 23).qty(2L).child(RecipeNode.builder().itemId(base + 22).qty(2L).build()).build();
		decide(w, age, "made", base + 23, d -> d.op(DecisionOp.RECIPE).ref(fill(age + " made sold")).from(0L).to(2L).tree(tree));
		decide(w, age, "reverse", base + 24, d -> d.op(DecisionOp.SWAP_REVERSE).ref(fill(age + " reverse sold")).from(0L).to(1L)
			.addRef(fill(age + " reverse again")));
		// made, and taken back: it stays taken back
		decide(w, age, "undone", base + 7, d -> d.op(DecisionOp.WRITEOFF).ref(fill(age + " policy bought")).from(5L).to(6L).writeoffMode(WriteoffMode.LOSS));
		decide(w, age, "undone", base + 7, d -> d.op(DecisionOp.WRITEOFF).ref(fill(age + " policy bought")).from(5L).to(6L).writeoffMode(WriteoffMode.LOSS)
			.revertedAt(now.get()));
		w.rt.engine().apply(A, PolicyRecord.builder().id(age + "-policy").account(A).itemId(base + 7).type(PolicyType.CONSUMED).since(0)
			.applyTo(ApplyTo.FUTURE_AND_PAST).modifiedAt(now.addAndGet(1_000)).build(), base + 7).join();
		Rule rule = Rule.builder().when(Rule.Predicate.builder().item(base + 8).build()).policy(PolicyType.POOL).pool(Pool.MERCH).build();
		decide(w, age, "rule", base + 8, d -> d.type(DecisionType.RULE).op(DecisionOp.POLICY).rule(rule).applyTo(ApplyTo.FUTURE_AND_PAST).since(0L));
	}

	private long orderTime(Client w, String trade) throws Exception
	{
		long[] at = {0};
		w.rt.profile().account(A).loadAll(e ->
		{
			if (e.getRecord() instanceof com.flippingutilities.v2.model.TradeRecord && ((com.flippingutilities.v2.model.TradeRecord) e.getRecord()).getId().equals(trade))
			{
				at[0] = ((com.flippingutilities.v2.model.TradeRecord) e.getRecord()).getCreatedAt();
			}
		});
		return at[0];
	}

	private void decide(Client w, String age, String id, int item, UnaryOperator<DecisionRecord.DecisionRecordBuilder> d)
	{
		DecisionRecord r = d.apply(DecisionRecord.builder().id(age + '-' + id).account(A).type(DecisionType.EDIT).pinned(true).madeAt(now.addAndGet(1_000))
			.origin(Origin.USER).modifiedAt(now.get())).build();
		if (r.getRevertedAt() != null)
		{
			r = r.toBuilder().madeAt(r.getMadeAt() - 1_000).build();
		}
		try
		{
			w.rt.engine().apply(A, r, item).join();
		}
		catch (java.util.concurrent.CompletionException e)
		{
			refused.add(r.getId());
		}
	}

	/** Each choice as it stands, with its time and items in the journal: they decide in which order choices count. */
	private static Map<String, String> choices(Client w)
	{
		Map<String, String> out = new TreeMap<>();
		w.rt.read(() ->
		{
			w.rt.profile().account(A).loadAll(e ->
			{
				LedgerRecord r = e.getRecord();
				if (r instanceof DecisionRecord && ((DecisionRecord) r).getOrigin() != Origin.MIGRATION)
				{
					out.put(((DecisionRecord) r).getId(), e.getArrivedAt() + " " + Arrays.toString(e.getItems()) + " " + RecordCodec.encode(r));
				}
				else if (r instanceof PolicyRecord)
				{
					out.put(((PolicyRecord) r).getId(), e.getArrivedAt() + " " + Arrays.toString(e.getItems()) + " " + RecordCodec.encode(r));
				}
			});
			return null;
		}).join();
		return out;
	}

	private static long lost(Client w)
	{
		return w.rt.notices().stream().filter(n -> n.getKind() == V2Runtime.Notice.Kind.CHOICES_LOST).mapToLong(V2Runtime.Notice::getCount).sum();
	}

	private static String figures(Client w)
	{
		// results have new ids, and are listed by them
		return RebuildCarriesFactsTest.withoutTxIds(view(w.rt)).lines().sorted().collect(Collectors.joining(System.lineSeparator()));
	}

	private Client restarted(Client w) throws Exception
	{
		close(w);
		now.addAndGet(70 * DAY); // nothing of it is recent any more
		Client n = client();
		await("open", () -> n.rt.upgraded(A) && n.rt.upgraded(B));
		n.rt.read(() -> null).join();
		settle();
		return n;
	}

	/** An order 1.x saved a part of, that went on in 2.0: a rebuild adds the rest to the file's part, and what was chosen about it stays. */
	@Test
	public void aboutAnOrderThatWentOn() throws Exception
	{
		seed(5, 6, B);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.CLASSIC, root, GSON);
		x.startEmpty(NAME);
		V1ClientSim.Order o = x.place(1333, true, 10, 9_000, 2, now.addAndGet(10_000));
		x.logout();
		String id = o.uuids.iterator().next();
		Client w = client();
		w.rt.onLogin(A, NAME, now.addAndGet(60_000));
		awaitUpgraded(w, NAME);
		long at = now.addAndGet(600_000);
		w.rt.observe(A, trade(id, true, 10, 90_000, at).toBuilder().itemId(1333).slot(o.slot).createdAt(o.started.toEpochMilli()).build(), at, at,
			Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
		ids.put("it", id);
		decide(w, "it", "move", 1333, d -> d.op(DecisionOp.MOVE).ref("f:" + id + ":1").from(3L).to(6L).pool(Pool.PERSONAL));
		assertEquals(Collections.emptyList(), refused);
		String figures = figures(w);
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.RECALC, MigrationMode.HYBRID, MigrationMode.RECALC})
		{
			now.addAndGet(60_000);
			assertTrue(w.rt.rebuild(A, mode, null, null).join());
			settle();
			assertEquals(0, lost(w));
			assertTrue(figures(w), figures(w).contains("hold PERSONAL [3, 27000]"));
			if (mode == MigrationMode.RECALC) // the other one doesn't take over what was bought in 1.x
			{
				assertEquals(figures, figures(w));
			}
		}
	}

	@Test
	@Category(SlowTests.class)
	public void everyKindOfChoiceStays() throws Exception
	{
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.RECALC, MigrationMode.HYBRID})
		{
			ids.clear();
			refused.clear();
			Client w = account();
			assertTrue(w.rt.rebuild(A, mode, null, null).join());
			settle();
			String without = figures(w);
			choose(w, "new");
			choose(w, "old");
			settle();
			Map<String, String> choices = choices(w);
			assertEquals(mode.toString(), mode == MigrationMode.RECALC ? Collections.emptyList() : ON_OLD_UNITS, refused);
			refused.removeAll(choices.keySet()); // undone since
			assertEquals(mode + ": " + choices.keySet(), 34 - refused.size(), choices.size());
			String figures = figures(w);
			assertTrue(!figures.equals(without));
			for (String when : new String[]{"at once", "again", "after a restart", "restored"})
			{
				String what = mode + ", " + when;
				if (when.equals("after a restart"))
				{
					w = restarted(w);
					figures = figures(w);
				}
				if (when.equals("restored"))
				{
					Path b = root.resolve("b.jsonl");
					w.rt.backupTo(A, Filepath.Unchecked.getRooted(b)).join();
					w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(b)).join();
				}
				else
				{
					assertTrue(w.rt.rebuild(A, mode, null, null).join());
				}
				settle();
				assertEquals(what, 0, lost(w));
				assertEquals(what, choices, choices(w));
				assertEquals(what, figures, figures(w));
			}
			w = restarted(w);
			assertEquals(mode + ", restarted", choices, choices(w));
			String recalculated = figures(w);
			if (mode == MigrationMode.RECALC)
			{
				// 1.x's results are kept now: what was chosen about the units they used has no place there, and the player hears of it
				assertTrue(w.rt.rebuild(A, MigrationMode.HYBRID, null, null).join());
				settle();
				assertEquals(choices, choices(w));
				assertEquals(6, lost(w));
				w.rt.rebuild(A, MigrationMode.HYBRID, null, null).join();
				assertEquals("until it is dismissed", 6, lost(w));
				w = restarted(w);
				assertEquals(6, lost(w));
				w.rt.dismissV1Notice(A).join();
				assertEquals(0, lost(w));
				w = restarted(w);
				assertEquals(0, lost(w));
				// recalculated again, they count again
				assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
				settle();
				assertEquals(0, lost(w));
				assertEquals(choices, choices(w));
				w = restarted(w);
				assertEquals(recalculated, figures(w));
			}
			tearDownClients();
			v1Seen.clear();
			clients.clear();
			setUpClients();
		}
	}
}
