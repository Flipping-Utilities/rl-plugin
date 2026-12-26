package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.OldStock;
import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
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
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.ui.model.ActionResult;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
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
		await("the other one", () -> w.rt.upgraded(B));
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

	/**
	 * Choices that name no part of such an order, made days after it: they still come after its rest. (The rest used to arrive with the
	 * rebuild: "match again" and a sale brought back lost their effect, and the sale took the dearer buy.)
	 */
	@Test
	public void afterAnOrderThatWentOn() throws Exception
	{
		for (String what : new String[]{"nothing", "match again", "brought back", "paired again", "rule"})
		{
			seed(5, 6, B);
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.CLASSIC, root, GSON);
			x.startEmpty(NAME);
			V1ClientSim.Order o = x.place(1333, true, 40, 9_000, 4, now.addAndGet(10_000));
			x.logout();
			String id = o.uuids.iterator().next();
			Client w = client();
			w.rt.onLogin(A, NAME, now.addAndGet(60_000));
			awaitUpgraded(w, NAME);
			await("the other one", () -> w.rt.upgraded(B));
			long at = now.addAndGet(600_000);
			w.rt.observe(A, trade(id, true, 40, 360_000, at).toBuilder().slot(o.slot).createdAt(o.started.toEpochMilli()).build(), at, at, Quality.LIVE).join();
			w.rt.observe(A, trade("dear", true, 40, 40 * 20_000, now.addAndGet(60_000)), now.get(), now.get(), Quality.LIVE).join();
			w.rt.observe(A, trade("sale", false, 40, 40 * 9_500, now.addAndGet(60_000)), now.get(), now.get(), Quality.LIVE).join();
			w.rt.onLogout(A);
			settle();
			now.addAndGet(3 * DAY);
			ids.put("sale", "sale");
			switch (what)
			{
				case "match again":
					decide(w, "a", "again", 1333, d -> d.op(DecisionOp.REMATCH).itemId(1333).since(0L));
					break;
				case "brought back":
					decide(w, "a", "deleted", 1333, d -> d.op(DecisionOp.DELETE_TRADE).tradeId("sale"));
					decide(w, "a", "back", 1333, d -> d.op(DecisionOp.INCLUDE_TRADE).tradeId("sale"));
					break;
				case "paired again":
					decide(w, "a", "paired", 1333, d -> d.op(DecisionOp.SWAP_REGULAR).ref(fill("sale")).from(0L).to(40L));
					break;
				case "rule":
					w.rt.engine().apply(A, PolicyRecord.builder().id("a-policy").account(A).itemId(1333).type(PolicyType.CONSUMED).since(0)
						.applyTo(ApplyTo.FUTURE_AND_PAST).modifiedAt(now.addAndGet(1_000)).build(), 1333).join();
					break;
				default:
			}
			assertEquals(Collections.emptyList(), refused);
			settle();
			String figures = figures(w);
			assertTrue(figures, what.equals("rule") || figures.contains("profit=12400"));
			for (int i = 0; i < 2; i++)
			{
				now.addAndGet(3 * DAY);
				assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
				settle();
				assertEquals(what + ", rebuild " + i, figures, figures(w));
				assertEquals(what, 0, lost(w));
			}
			startOver();
		}
	}

	private void startOver() throws Exception
	{
		tearDownClients();
		v1Seen.clear();
		clients.clear();
		setUpClients();
	}

	/** A 1.x file with two recipes, or the second one only: each made one thing of another. */
	private void makerFile(boolean both) throws Exception
	{
		v1MayChange(makerFile(root, NAME, A, both, 1_797_000_000_000L - 100 * DAY));
	}

	static Path makerFile(Path root, String name, String hash, boolean both, long t) throws Exception
	{
		List<String> items = new ArrayList<>();
		List<String> recipes = new ArrayList<>();
		for (int k = 0; k < 2; k++)
		{
			int part = 4151 + 10 * k;
			items.add(item(part, offer("part" + k, true, part, 2, 1_000, t, 2 * k)));
			items.add(item(part + 2, offer("made" + k, false, part + 2, 2, 9_000, t + DAY, 2 * k + 1)));
			if (k == 1 || both)
			{
				recipes.add("{'timeOfCreation':" + (t + 2 * DAY + k) + ",'coinCost':0,'inputs':{'" + part + "':{'part" + k + "':{'offerUuid':'part" + k
					+ "','amountConsumed':2}}},'outputs':{'" + (part + 2) + "':{'made" + k + "':{'offerUuid':'made" + k + "','amountConsumed':2}}}}");
			}
		}
		Path f = root.resolve(name + ".json");
		Files.write(f, ("{'trades':[" + String.join(",", items) + "],'recipeFlipGroups':[{'recipeKey':'r','recipeFlips':[" + String.join(",", recipes)
			+ "]}],'accountId':'" + hash + "','lastModifiedAt':1700000000001}").replace('\'', '"').getBytes(StandardCharsets.UTF_8));
		return f;
	}

	private static String item(int id, String offers)
	{
		return "{'id':" + id + ",'name':'i','tGL':70,'h':{'sO':[" + offers + "]}}";
	}

	private static String offer(String id, boolean buy, int item, int q, long p, long at, int slot)
	{
		return "{'uuid':'" + id + "','b':" + buy + ",'id':" + item + ",'cQIT':" + q + ",'p':" + p + ",'t':" + at + ",'s':" + slot + ",'st':'"
			+ (buy ? "BOUGHT" : "SOLD") + "','tAA':1,'tSFO':10,'tQIT':" + q + ",'tradeStartedAt':" + (at - 3_600_000L) + "}";
	}

	/** The recipe that made what a sale sold, in the journal now. */
	static String recipeOf(V2Runtime rt, String account, String sale)
	{
		String[] id = {null};
		rt.read(() ->
		{
			rt.profile().account(account).loadAll(e ->
			{
				LedgerRecord r = e.getRecord();
				if (r instanceof DecisionRecord && ((DecisionRecord) r).getOp() == DecisionOp.RECIPE && ("f:" + sale + ":0").equals(((DecisionRecord) r).getRef()))
				{
					id[0] = ((DecisionRecord) r).getId();
				}
			});
			return null;
		}).join();
		return id[0];
	}

	/** A recipe the upgrade took over from 1.x, taken apart with the item page's button, stays apart; and is a recipe again once that is undone. */
	@Test
	public void aRecipeOf1xTakenApart() throws Exception
	{
		makerFile(true);
		Client w = client();
		awaitUpgraded(w, NAME);
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		settle();
		String recipes = figures(w);
		TradeEdits edits = new TradeEdits(() -> w.rt, () -> java.time.ZoneOffset.UTC);
		now.addAndGet(DAY);
		ActionResult apart = edits.apply(4163, A + ":r:" + recipeOf(w.rt, A, "made1"));
		assertTrue(apart.getMessage(), apart.getMessage().startsWith("Not a recipe any more"));
		String figures = figures(w);
		assertTrue(!figures.equals(recipes));
		// 1.x's own results in between: they are as 1.x had them, and it is apart again when recalculated
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.RECALC, MigrationMode.HYBRID, MigrationMode.RECALC, MigrationMode.RECALC})
		{
			now.addAndGet(DAY);
			assertTrue(w.rt.rebuild(A, mode, null, null).join());
			settle();
			assertEquals(0, lost(w));
			if (mode == MigrationMode.RECALC)
			{
				assertEquals(figures, figures(w));
			}
		}
		apart.getUndo().run();
		assertEquals(recipes, figures(w));
		now.addAndGet(DAY);
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		settle();
		assertEquals(recipes, figures(w));
	}

	/** The upgrade numbers the file's recipes. With the first one gone from it, the same one is apart, not the one that has its number now. */
	@Test
	public void aRecipeTakenApartInAChangedFile() throws Exception
	{
		makerFile(true);
		Client w = client();
		awaitUpgraded(w, NAME);
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		settle();
		TradeEdits edits = new TradeEdits(() -> w.rt, () -> java.time.ZoneOffset.UTC);
		String was = recipeOf(w.rt, A, "made1");
		assertTrue(edits.apply(4163, A + ":r:" + was).isOk());
		assertTrue(edits.apply(4153, A + ":r:" + recipeOf(w.rt, A, "made0")).isOk());
		makerFile(false);
		now.addAndGet(DAY);
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		settle();
		assertTrue(!was.equals(recipeOf(w.rt, A, "made1")));
		assertTrue(figures(w), figures(w).contains("pos 4161 2 2000"));
		assertTrue("it isn't made again as the file lacks it: " + figures(w), figures(w).contains("pos 4151 2 2000"));
	}

	private static final String[] FLIPS = {
		// a set taken apart: its two pieces, and 100 gp besides
		flip(1, 100, "'5000':{'set':3}", "'5001':{'pieceA':3},'5002':{'pieceB':3}"),
		// sold in two orders, made of two things
		flip(2, 0, "'5011':{'partA':5},'5012':{'partB':10}", "'5010':{'soldA':2,'soldB':3}"),
		// two of one sale: of different purchases, and of the same one
		flip(3, 0, "'5021':{'fromA':4}", "'5020':{'both':4}"), flip(4, 7, "'5021':{'fromB':6}", "'5020':{'both':6}"),
		flip(5, 0, "'5031':{'from':2}", "'5030':{'twice':2}"), flip(6, 0, "'5031':{'from':5}", "'5030':{'twice':5}")};

	private static String flip(int k, long coins, String of, String made)
	{
		java.util.function.UnaryOperator<String> side = s -> s.replaceAll("'(\\w+)':(\\d+)", "'$1':{'offerUuid':'$1','amountConsumed':$2}");
		return "{'timeOfCreation':" + (1_797_000_000_000L - 98 * DAY + k) + ",'coinCost':" + coins + ",'inputs':{" + side.apply(of) + "},'outputs':{" + side.apply(made) + "}}";
	}

	/** @param with which of {@link #FLIPS} it has */
	private void flipsFile(java.util.function.IntPredicate with) throws Exception
	{
		long t = 1_797_000_000_000L - 100 * DAY;
		String[][] all = {{"5000", "set 1 3 90000"}, {"5001", "pieceA 0 3 70000"}, {"5002", "pieceB 0 3 50000"}, {"5010", "soldA 0 2 9000", "soldB 0 3 9500"},
			{"5011", "partA 1 5 1000"}, {"5012", "partB 1 10 300"}, {"5020", "both 0 10 4000"}, {"5021", "fromA 1 4 1100", "fromB 1 6 1200", "more 1 5 900"},
			{"5030", "twice 0 9 700"}, {"5031", "from 1 9 200"}, {"5040", "plain 1 4 500", "sold 0 3 800"}};
		List<String> items = new ArrayList<>();
		int slot = 0;
		for (String[] i : all)
		{
			List<String> offers = new ArrayList<>();
			for (int k = 1; k < i.length; k++)
			{
				String[] o = i[k].split(" ");
				boolean buy = o[1].equals("1");
				offers.add(offer(o[0], buy, Integer.parseInt(i[0]), Integer.parseInt(o[2]), Long.parseLong(o[3]), t + (buy ? 0 : DAY) + 1_000 * k, slot++ % 8));
			}
			items.add(item(Integer.parseInt(i[0]), String.join(",", offers)));
		}
		List<String> flips = new ArrayList<>();
		for (int k = 0; k < FLIPS.length; k++)
		{
			if (with.test(k))
			{
				flips.add(FLIPS[k]);
			}
		}
		Path f = root.resolve(NAME + ".json");
		Files.write(f, ("{'trades':[" + String.join(",", items) + "],'recipeFlipGroups':[{'recipeKey':'r','recipeFlips':[" + String.join(",", flips)
			+ "]}],'accountId':'" + A + "','lastModifiedAt':1700000000001}").replace('\'', '"').getBytes(StandardCharsets.UTF_8));
		v1MayChange(f);
	}

	/** Without how many results it is: "The 2.0 way" has two of a flip that was sold in two orders. */
	private static String money(Client w)
	{
		return figures(w).lines().filter(l -> !l.startsWith(" act ") && !l.startsWith(" tx ")).map(l -> l.replaceAll("count=[0-9]+", "")).collect(Collectors.joining(System.lineSeparator()));
	}

	/**
	 * 1.x lost some or all of its recipe flips after the upgrade: a rebuild makes them again as the upgrade had them, in either way, and also once
	 * the account started at zero in between. The figures are those of a file that still has them.
	 */
	@Test
	public void recipeFlipsThat1xLostStay() throws Exception
	{
		MigrationMode r = MigrationMode.RECALC, h = MigrationMode.HYBRID, f = MigrationMode.FRESH;
		for (MigrationMode[] ways : new MigrationMode[][]{{r, r, h, r, f, r, h}, {h, h, r, r, h, f, h, r}})
		{
			List<String> were = new ArrayList<>();
			for (int lost = -1; lost <= FLIPS.length; lost++)
			{
				int gone = lost;
				now.set(1_797_000_000_000L);
				flipsFile(k -> true);
				Client w = client();
				awaitUpgraded(w, NAME);
				assertTrue(w.rt.rebuild(A, ways[0], null, null).join());
				settle();
				flipsFile(k -> gone < 0 || gone < FLIPS.length && k != gone);
				for (int i = 0; i < ways.length; i++)
				{
					String msg = Arrays.toString(ways) + ", " + i + ", lost " + (lost == FLIPS.length ? "all" : String.valueOf(lost));
					if (i > 0)
					{
						now.addAndGet(DAY);
						assertTrue(msg, w.rt.rebuild(A, ways[i], null, null).join());
						settle();
					}
					if (lost < 0)
					{
						were.add(money(w));
					}
					assertEquals(msg, were.get(i), money(w));
					assertEquals(msg, 0, lost(w));
				}
				startOver();
			}
		}
	}

	/** What was answered about old stock in the upgrade's wizard stays too, unless it is answered anew. */
	@Test
	public void theWizardsAnswerAboutOldStock() throws Exception
	{
		now.addAndGet(-500 * DAY);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.CLASSIC, root, GSON);
		x.startEmpty(NAME);
		for (int i = 0; i < 12; i++)
		{
			x.place(5000 + i, true, 3, 1_000 + i, 3, now.addAndGet(60_000));
		}
		now.addAndGet(500 * DAY);
		x.place(5100, true, 1, 1_000, 1, now.addAndGet(60_000));
		x.logout();
		seed(5, 6, B);
		Client w = client();
		w.rt.onLogin(A, NAME, now.addAndGet(60_000));
		awaitUpgraded(w, NAME);
		await("the other one", () -> w.rt.upgraded(B));
		w.rt.onLogout(A);
		String open = figures(w);
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, OldStock.Answer.USED).join());
		settle();
		String used = figures(w);
		assertTrue(!open.equals(used));
		for (int i = 0; i < 2; i++)
		{
			now.addAndGet(DAY);
			assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
			settle();
			assertEquals(used, figures(w));
		}
		assertTrue(w.rt.rebuild(A, MigrationMode.HYBRID, null, null).join());
		settle();
		assertEquals("1.x's results have none open: nothing to tell", 0, lost(w));
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, OldStock.Answer.KEEP).join());
		settle();
		String kept = figures(w);
		assertEquals("answered anew", open.replaceAll("answers .*", ""), kept.replaceAll("answers .*", ""));
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		settle();
		assertEquals(kept, figures(w));
	}

	/**
	 * Units of one of the parts of an order are the same units after a rebuild, also when 1.x saved more of the order meanwhile: its file
	 * then has the first ones in one part.
	 */
	@Test
	public void aboutUnitsOfAPart() throws Exception
	{
		for (boolean savedMore : new boolean[]{false, true})
		{
			seed(5, 6, B);
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.CLASSIC, root, GSON);
			x.startEmpty(NAME);
			V1ClientSim.Order o = x.place(1333, true, 100, 9_000, 10, now.addAndGet(10_000));
			x.logout();
			String id = o.uuids.iterator().next();
			Client w = client();
			w.rt.onLogin(A, NAME, now.addAndGet(60_000));
			awaitUpgraded(w, NAME);
			await("the other one", () -> w.rt.upgraded(B));
			w.rt.onLogout(A);
			settle();
			if (savedMore)
			{
				x.login(NAME);
				x.snapshot(o, 20, now.addAndGet(600_000));
				x.logout();
				v1MayChange(root.resolve(NAME + ".json"));
				w.rt.checkV1Soon();
				settle();
			}
			w.rt.onLogin(A, NAME, now.addAndGet(60_000));
			for (int filled = savedMore ? 100 : 30; filled <= 100; filled += 70)
			{
				long at = now.addAndGet(2 * 3_600_000L);
				w.rt.observe(A, trade(id, true, 100, 90_000, at).toBuilder().slot(o.slot).createdAt(o.started.toEpochMilli()).offerPrice(9_000L).filledQty(filled)
					.spent(filled == 30 ? 270_000 : 760_000).state(filled == 100 ? TradeState.COMPLETE : TradeState.ACTIVE).build(), at, at, Quality.LIVE).join();
				now.addAndGet(60_000);
				w.rt.tickNow().join(); // recorded: a part of its own
				settle();
			}
			w.rt.onLogout(A);
			settle();
			decide(w, "it", "first", 1333, d -> d.op(DecisionOp.MOVE).ref("f:" + id + ":0").from(0L).to(1L).pool(Pool.PERSONAL));
			decide(w, "it", "second", 1333, d -> d.op(DecisionOp.MOVE).ref("f:" + id + ":1").from(0L).to(5L).pool(Pool.PERSONAL));
			decide(w, "it", "third", 1333, d -> d.op(DecisionOp.MOVE).ref("f:" + id + ":2").from(0L).to(7L).pool(Pool.PERSONAL));
			// changed within the same millisecond: only the last version counts, also for what the player is told
			decide(w, "it", "again", 1333, d -> d.op(DecisionOp.MOVE).ref("f:" + id + ":1").from(5L).to(7L).pool(Pool.PERSONAL));
			decide(w, "it", "again", 1333, d -> d.op(DecisionOp.MOVE).ref("f:" + id + ":2").from(8L).to(9L).pool(Pool.PERSONAL).madeAt(now.addAndGet(-1_000)));
			assertEquals(Collections.emptyList(), refused);
			assertTrue(figures(w), figures(w).contains("hold PERSONAL [14, " + (9_000 + 5 * 9_000 + 8 * 7_000) + "]"));
			String figures = figures(w);
			for (int i = 0; i < 3; i++)
			{
				now.addAndGet(DAY);
				assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
				settle();
				assertEquals(figures, figures(w));
				assertEquals(0, lost(w));
			}
			startOver();
		}
	}

	/**
	 * Any choices, in any order, about any trade of a random history with an order that went on in 2.0: nothing changes with a rebuild, or a
	 * second one. {@code -Dv2.choices.seeds=} runs others.
	 */
	@Test
	@Category(SlowTests.class)
	public void anyChoicesOnARandomHistory() throws Exception
	{
		for (Object[] seed : seeds("v2.choices.seed", "v2.choices.seeds", 1, 2, 3))
		{
			for (MigrationMode mode : new MigrationMode[]{MigrationMode.RECALC, MigrationMode.HYBRID})
			{
				anyChoices((Long) seed[0], mode);
				startOver();
			}
		}
	}

	private void anyChoices(long seed, MigrationMode mode) throws Exception
	{
		Random rnd = new Random(seed * 31 + 7);
		String name = seed(seed, 60, A);
		seed(5000 + seed, 6, B);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.CLASSIC, root, GSON);
		x.login(name);
		V1ClientSim.Order o = x.place(1333, true, 40, 9_000, 4, now.addAndGet(10_000));
		x.logout();
		String id = o.uuids.iterator().next();
		Client v = client();
		v.rt.onLogin(A, name, now.addAndGet(60_000));
		awaitUpgraded(v, name);
		await("the other one", () -> v.rt.upgraded(B));
		for (int filled = 14; filled <= 40; filled += 13)
		{
			long at = now.addAndGet(2 * 3_600_000L);
			v.rt.observe(A, trade(id, true, 40, 360_000, at).toBuilder().slot(o.slot).createdAt(o.started.toEpochMilli()).offerPrice(9_000L).filledQty(filled)
				.spent(filled * 9_000L).state(filled == 40 ? TradeState.COMPLETE : TradeState.ACTIVE).build(), at, at, Quality.LIVE).join();
			now.addAndGet(60_000);
			v.rt.tickNow().join(); // recorded: a part of its own
			v.rt.observe(A, trade("s" + filled, false, 5, 5 * 9_500, now.get()).toBuilder().slot(7).build(), now.get(), now.get(), Quality.LIVE).join();
		}
		assertTrue(v.rt.rebuild(A, mode, null, null).join());
		settle();
		List<FillRecord> all = new ArrayList<>(allFills(v));
		List<FillRecord> ordered = all.stream().filter(f -> f.getItemId() == 1333).collect(Collectors.toList());
		assertEquals(4, ordered.stream().filter(f -> f.getTradeId().equals(id)).count());
		Map<String, Integer> itemOf = new HashMap<>();
		List<DecisionRecord> made = new ArrayList<>();
		for (int i = 0; i < 60; i++)
		{
			now.addAndGet(1_000 + rnd.nextInt(3_600_000));
			FillRecord f = rnd.nextInt(4) == 0 ? ordered.get(rnd.nextInt(ordered.size())) : all.get(rnd.nextInt(all.size()));
			if (rnd.nextInt(5) == 0)
			{
				long q = 1 + rnd.nextInt(20);
				v.rt.observe(A, trade("n" + i, rnd.nextBoolean(), q, q * Math.max(1, f.getSpent() / f.getQty()), now.get()).toBuilder().itemId(f.getItemId())
					.build(), now.get(), now.get(), Quality.LIVE).join();
				continue;
			}
			LedgerRecord r = any(rnd, "c" + i, f);
			if (r == null)
			{
				if (!made.isEmpty())
				{
					int at = rnd.nextInt(made.size());
					DecisionRecord m = made.get(at);
					m = m.toBuilder().revertedAt(m.isActive() ? (Long) now.get() : null).modifiedAt(now.get()).build();
					if (fits(v, m, itemOf.get(m.getId())))
					{
						made.set(at, m);
					}
				}
			}
			else if (fits(v, r, f.getItemId()) && r instanceof DecisionRecord)
			{
				made.add((DecisionRecord) r);
				itemOf.put(((DecisionRecord) r).getId(), f.getItemId());
			}
		}
		settle();
		close(v);
		now.addAndGet(70 * DAY);
		Client u = client();
		await("open", () -> u.rt.upgraded(A) && u.rt.upgraded(B));
		u.rt.read(() -> null).join();
		settle();
		String figures = figures(u);
		Map<String, String> choices = choices(u);
		String what = "seed " + seed + ", " + mode;
		assertTrue(what + ": " + choices.size(), choices.size() > 15);
		for (int i = 0; i < 2; i++)
		{
			now.addAndGet(60_000);
			assertTrue(u.rt.rebuild(A, mode, null, null).join());
			settle();
			assertEquals(what, figures, figures(u));
			assertEquals(what, choices, choices(u));
			assertEquals(what, 0, lost(u));
		}
	}

	private static java.util.Collection<FillRecord> allFills(Client w)
	{
		Map<String, FillRecord> out = new TreeMap<>();
		w.rt.read(() ->
		{
			w.rt.profile().account(A).loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord)
				{
					out.put(((FillRecord) e.getRecord()).ref(), (FillRecord) e.getRecord());
				}
			});
			return null;
		}).join();
		return out.values();
	}

	private static boolean fits(Client w, LedgerRecord r, int item)
	{
		try
		{
			w.rt.engine().apply(A, r, item).join();
			return true;
		}
		catch (java.util.concurrent.CompletionException e)
		{
			return false;
		}
	}

	/** Some choice about a fill, or null: take one back, or make it again. */
	private LedgerRecord any(Random rnd, String id, FillRecord f)
	{
		long from = rnd.nextInt((int) Math.min(1_000, f.getQty()));
		long to = Math.min(f.getQty(), from + 1 + rnd.nextInt(5));
		boolean buy = f.isBuy();
		DecisionRecord.DecisionRecordBuilder d = DecisionRecord.builder().id(id).account(A).type(DecisionType.EDIT).pinned(true).madeAt(now.get())
			.modifiedAt(now.get()).origin(Origin.USER);
		DecisionRecord.DecisionRecordBuilder units = d.build().toBuilder().ref(f.ref()).from(from).to(to);
		switch (rnd.nextInt(11))
		{
			case 0:
				return d.op(DecisionOp.DELETE_TRADE).tradeId(f.getTradeId()).build();
			case 1:
				return d.op(DecisionOp.INCLUDE_TRADE).tradeId(f.getTradeId()).build();
			case 2:
				return d.op(DecisionOp.POOL_TRADE).tradeId(f.getTradeId()).pool(rnd.nextBoolean() ? Pool.MERCH : Pool.PERSONAL).build();
			case 3:
				return buy ? units.op(DecisionOp.MOVE).pool(Pool.PERSONAL).build()
					: units.op(DecisionOp.PRODUCED).type(DecisionType.ANSWER).key("k" + id).producedMode(ProducedMode.ZERO).build();
			case 4:
				return buy ? units.op(DecisionOp.WRITEOFF).writeoffMode(WriteoffMode.LOSS).reason("used").build() : units.op(DecisionOp.SWAP_REVERSE).build();
			case 5:
				return buy ? units.op(DecisionOp.TRANSFER).toAccount(B).build() : units.op(DecisionOp.SWAP_REGULAR).build();
			case 6:
				return d.op(DecisionOp.REMATCH).itemId(f.getItemId()).since(f.getAtMin()).build();
			case 7:
				return PolicyRecord.builder().id(id).account(A).itemId(f.getItemId()).type(PolicyType.CONSUMED).since(f.getAtMin())
					.applyTo(rnd.nextBoolean() ? ApplyTo.FUTURE : ApplyTo.FUTURE_AND_PAST).modifiedAt(now.get()).build();
			default:
				return null;
		}
	}

	/** An account that takes over a 1.x file of an earlier name keeps its choices too, and what it answered about old stock. */
	@Test
	@Category(SlowTests.class)
	public void throughAClaim() throws Exception
	{
		for (boolean answered : new boolean[]{false, true})
		{
			ids.clear();
			refused.clear();
			long end = now.get();
			now.set(end - 390 * DAY);
			V1ClientSim y = new V1ClientSim("1.x", V1ClientSim.Flavour.CLASSIC, root, GSON);
			y.startEmpty("Earlier Name");
			y.place(7777, true, 3, 500, 3, now.addAndGet(60_000));
			y.logout();
			now.set(end);
			Client w = account();
			if (answered)
			{
				assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, OldStock.Answer.USED).join());
				choose(w, "new");
			}
			else
			{
				choose(w, "new");
				choose(w, "old");
				assertEquals(Collections.emptyList(), refused);
			}
			settle();
			w = restarted(w);
			Map<String, String> choices = choices(w);
			List<String> figures = without(7777, w);
			Client c = w;
			await("read", () -> c.rt.claimable().stream().anyMatch(f -> f.getOrders() != null));
			w.rt.claim("Earlier Name.json", A).join();
			settle();
			assertEquals(0, lost(w));
			assertEquals(choices, choices(w));
			assertEquals(figures, without(7777, w));
			// (what the player said about old stock was about the units there were then)
			assertTrue("the file's trades came", figures(w).contains("pos 7777 3 1500 "));
			w = restarted(w);
			assertEquals(choices, choices(w));
			assertEquals(figures, without(7777, w));
			startOver();
		}
	}

	private static List<String> without(int item, Client w)
	{
		return figures(w).lines().filter(l -> !l.contains(String.valueOf(item)) && !l.startsWith(" hold FLIP ")).collect(Collectors.toList());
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
				assertTrue(w.rt.rebuild(A, MigrationMode.HYBRID, null, null).join());
				assertEquals("the same ones aren't told again", 0, lost(w));
				// recalculated again, they count again
				assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
				settle();
				assertEquals(0, lost(w));
				assertEquals(choices, choices(w));
				w = restarted(w);
				assertEquals(recalculated, figures(w));
			}
			startOver();
		}
	}
}
