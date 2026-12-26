package com.flippingutilities.v2.model;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Short-key JSON codec of every {@link LedgerRecord} (docs/v2/records.md, "Encoding"). One record = one compact JSON
 * object whose first key is {@code k}. Nulls, false flags and zero defaults are omitted. Keys this version doesn't
 * know are kept in the record's {@code extra} and written back. Uses only Gson's tree API, so it works with the
 * Gson version RuneLite injects; {@link #TYPE_ADAPTER} plugs it into that Gson for sync payloads.
 *
 * <p>How it writes trades, fills and transactions is part of the closed-month format ({@code storage.columns}), which gives
 * lines back by encoding their record again: what an existing record encodes to must never change.
 */
public final class RecordCodec
{
	private RecordCodec()
	{
	}

	/** Gson adapter for {@link LedgerRecord} fields (register with {@code gson.newBuilder()}). */
	public static final TypeAdapter<LedgerRecord> TYPE_ADAPTER = new TypeAdapter<LedgerRecord>()
	{
		@Override
		public void write(JsonWriter out, LedgerRecord value) throws IOException
		{
			if (value == null)
			{
				out.nullValue();
				return;
			}
			writeElement(out, RecordCodec.toJson(value));
		}

		@Override
		@SuppressWarnings("deprecation")
		public LedgerRecord read(JsonReader in)
		{
			JsonElement e = new JsonParser().parse(in);
			if (e.isJsonNull())
			{
				return null;
			}
			if (!e.isJsonObject())
			{
				throw new RecordFormatException("a record must be a JSON object");
			}
			return RecordCodec.fromJson(e.getAsJsonObject());
		}
	};

	// ------------------------------------------------------------------ entry points

	/** One journal line (no trailing newline). */
	public static String encode(LedgerRecord r)
	{
		if (r instanceof UnknownRecord)
		{
			return ((UnknownRecord) r).getJson();
		}
		return toJson(r).toString();
	}

	@SuppressWarnings("deprecation")
	public static LedgerRecord decode(String line)
	{
		JsonElement e;
		try
		{
			e = new JsonParser().parse(line);
		}
		catch (JsonParseException | IllegalStateException ex)
		{
			throw new RecordFormatException("not JSON: " + ex.getMessage(), ex);
		}
		if (e == null || !e.isJsonObject())
		{
			throw new RecordFormatException("a record must be a JSON object");
		}
		LedgerRecord r = fromJson(e.getAsJsonObject());
		if (r instanceof UnknownRecord)
		{
			return new UnknownRecord(r.kind(), line);
		}
		return r;
	}

	public static JsonObject toJson(LedgerRecord r)
	{
		if (r instanceof TradeRecord)
		{
			return trade((TradeRecord) r);
		}
		if (r instanceof FillRecord)
		{
			return fill((FillRecord) r);
		}
		if (r instanceof MovementRecord)
		{
			return movement((MovementRecord) r);
		}
		if (r instanceof TransactionRecord)
		{
			return transaction((TransactionRecord) r);
		}
		if (r instanceof VoidRecord)
		{
			return voidRec((VoidRecord) r);
		}
		if (r instanceof DecisionRecord)
		{
			return decision((DecisionRecord) r);
		}
		if (r instanceof AccountRecord)
		{
			return account((AccountRecord) r);
		}
		if (r instanceof GroupRecord)
		{
			return group((GroupRecord) r);
		}
		if (r instanceof PolicyRecord)
		{
			return policy((PolicyRecord) r);
		}
		if (r instanceof SuggestionRecord)
		{
			return suggestion((SuggestionRecord) r);
		}
		if (r instanceof HeaderRecord)
		{
			return header((HeaderRecord) r);
		}
		if (r instanceof UnknownRecord)
		{
			return parseObject(((UnknownRecord) r).getJson());
		}
		throw new IllegalArgumentException("unsupported record " + r.getClass());
	}

	public static LedgerRecord fromJson(JsonObject o)
	{
		In in = new In(o);
		String k = in.reqStr("k");
		try
		{
			switch (k)
			{
				case Kinds.TRADE:
					return trade(in);
				case Kinds.FILL:
					return fill(in);
				case Kinds.MOVEMENT:
					return movement(in);
				case Kinds.TRANSACTION:
					return transaction(in);
				case Kinds.VOID:
					return voidRec(in);
				case Kinds.DECISION:
					return decision(in);
				case Kinds.ACCOUNT:
					return account(in);
				case Kinds.GROUP:
					return group(in);
				case Kinds.POLICY:
					return policy(in);
				case Kinds.SUGGESTION:
					return suggestion(in);
				case Kinds.HEADER:
					return header(in);
				default:
					return new UnknownRecord(k, o.toString());
			}
		}
		catch (ClassCastException | IllegalStateException | NumberFormatException | UnsupportedOperationException
			| ArithmeticException | IndexOutOfBoundsException ex)
		{
			throw new RecordFormatException("bad '" + k + "' record: " + ex.getMessage(), ex);
		}
	}

	// ------------------------------------------------------------------ records

	private static JsonObject trade(TradeRecord r)
	{
		Out o = new Out(Kinds.TRADE);
		o.str("i", r.getId());
		o.str("ac", r.getAccount());
		o.num("it", r.getItemId());
		o.bool("b", r.isBuy());
		o.num("sl", r.getSlot());
		o.num("p", r.getOfferPrice());
		o.num("q", r.getTotalQty());
		o.num("f", r.getFilledQty());
		o.num("sp", r.getSpent());
		o.en("st", r.getState());
		o.num("c", r.getCreatedAt());
		o.num("u", r.getUpdatedAt());
		o.num("tk", r.getTicksToFirstFill());
		o.str("src", r.getSource());
		o.str("n", r.getNote());
		o.flag("x", r.isExcluded());
		o.flag("del", r.isDeleted());
		o.en("pl", r.getPool());
		o.num("mt", r.getModifiedAt());
		o.str("sa", r.getSameAs());
		return o.done(r.getExtra());
	}

	private static TradeRecord trade(In in)
	{
		return TradeRecord.builder()
			.id(in.reqStr("i"))
			.account(in.str("ac"))
			.itemId(in.reqInt("it"))
			.buy(in.reqBool("b"))
			.slot(in.integer("sl"))
			.offerPrice(in.lng("p"))
			.totalQty(in.reqLong("q"))
			.filledQty(in.reqLong("f"))
			.spent(in.reqLong("sp"))
			.state(in.reqEn("st", TradeState::fromWire))
			.createdAt(in.reqLong("c"))
			.updatedAt(in.reqLong("u"))
			.ticksToFirstFill(in.integer("tk"))
			.source(in.str("src"))
			.note(in.str("n"))
			.excluded(in.flag("x"))
			.deleted(in.flag("del"))
			.pool(in.en("pl", Pool::fromWire))
			.modifiedAt(in.lng("mt"))
			.sameAs(in.str("sa"))
			.extra(in.extra())
			.build();
	}

	private static JsonObject fill(FillRecord r)
	{
		Out o = new Out(Kinds.FILL);
		o.str("t", r.getTradeId());
		o.num("s", r.getSeq());
		o.str("ac", r.getAccount());
		o.num("it", r.getItemId());
		o.bool("b", r.isBuy());
		o.num("q", r.getQty());
		o.num("sp", r.getSpent());
		o.num("a0", r.getAtMin());
		if (r.getAtMax() != r.getAtMin())
		{
			o.num("a1", r.getAtMax());
		}
		o.en("ql", r.getQuality());
		return o.done(r.getExtra());
	}

	private static FillRecord fill(In in)
	{
		long atMin = in.reqLong("a0");
		Long atMax = in.lng("a1");
		return FillRecord.builder()
			.tradeId(in.reqStr("t"))
			.seq(in.reqInt("s"))
			.account(in.str("ac"))
			.itemId(in.reqInt("it"))
			.buy(in.reqBool("b"))
			.qty(in.reqLong("q"))
			.spent(in.reqLong("sp"))
			.atMin(atMin)
			.atMax(atMax == null ? atMin : atMax)
			.quality(in.reqEn("ql", Quality::fromWire))
			.extra(in.extra())
			.build();
	}

	private static JsonObject movement(MovementRecord r)
	{
		Out o = new Out(Kinds.MOVEMENT);
		o.str("i", r.getId());
		o.str("ac", r.getAccount());
		o.num("it", r.getItemId());
		o.num("q", r.getQty());
		o.num("val", r.getValue());
		o.en("ty", r.getType());
		o.num("a", r.getAt());
		o.en("pl", r.getPool());
		o.en("src", r.getOrigin());
		o.str("n", r.getNote());
		o.flag("del", r.isDeleted());
		o.num("mt", r.getModifiedAt());
		return o.done(r.getExtra());
	}

	private static MovementRecord movement(In in)
	{
		return MovementRecord.builder()
			.id(in.reqStr("i"))
			.account(in.str("ac"))
			.itemId(in.reqInt("it"))
			.qty(in.reqLong("q"))
			.value(in.lng("val"))
			.type(in.reqEn("ty", MovementKind::fromWire))
			.at(in.reqLong("a"))
			.pool(in.en("pl", Pool::fromWire))
			.origin(in.en("src", Origin::fromWire))
			.note(in.str("n"))
			.deleted(in.flag("del"))
			.modifiedAt(in.lng("mt"))
			.extra(in.extra())
			.build();
	}

	private static JsonObject transaction(TransactionRecord r)
	{
		Out o = new Out(Kinds.TRANSACTION);
		o.str("i", r.getId());
		o.str("ac", r.getAccount());
		o.str("g", r.getGroup());
		o.en("ty", r.getType());
		if (r.getState() != null && r.getState() != TxState.CLOSED)
		{
			o.en("st", r.getState());
		}
		o.en("m", r.getMethod());
		if (r.getPool() != null && r.getPool() != Pool.FLIP)
		{
			o.en("pl", r.getPool());
		}
		o.legs("in", r.getInputs(), true);
		o.legs("out", r.getOutputs(), true);
		o.legs("mk", r.getMakes(), false);
		o.num("c", r.getCost());
		o.num("pr", r.getProceeds());
		o.nz("tx", r.getTax());
		o.nz("oc", r.getOtherCost());
		o.nz("rt", r.getRetained());
		o.num("pf", r.getProfit());
		o.num("oa", r.getOpenedAt());
		o.num("a", r.getClosedAt());
		o.en("wm", r.getWriteoffMode());
		o.str("why", r.getReason());
		o.en("pm", r.getProducedMode());
		o.num("uv", r.getUnitValue());
		if (r.getTree() != null)
		{
			o.o.add("tree", node(r.getTree()));
		}
		o.str("pv", r.getProvenance());
		o.str("sup", r.getSupersedes());
		o.str("n", r.getNote());
		o.num("cr", r.getCreatedAt());
		return o.done(r.getExtra());
	}

	private static TransactionRecord transaction(In in)
	{
		TxState state = in.en("st", TxState::fromWire);
		Pool pool = in.en("pl", Pool::fromWire);
		JsonElement tree = in.raw("tree");
		return TransactionRecord.builder()
			.id(in.reqStr("i"))
			.account(in.str("ac"))
			.group(in.str("g"))
			.type(in.reqEn("ty", TxKind::fromWire))
			.state(state == null ? TxState.CLOSED : state)
			.method(in.reqEn("m", Method::fromWire))
			.pool(pool == null ? Pool.FLIP : pool)
			.inputs(in.legs("in"))
			.outputs(in.legs("out"))
			.makes(in.legs("mk"))
			.cost(in.lng("c"))
			.proceeds(in.lng("pr"))
			.tax(in.lngOr("tx", 0))
			.otherCost(in.lngOr("oc", 0))
			.retained(in.lngOr("rt", 0))
			.profit(in.lng("pf"))
			.openedAt(in.lng("oa"))
			.closedAt(in.reqLong("a"))
			.writeoffMode(in.en("wm", WriteoffMode::fromWire))
			.reason(in.str("why"))
			.producedMode(in.en("pm", ProducedMode::fromWire))
			.unitValue(in.lng("uv"))
			.tree(tree == null ? null : node(new In(tree.getAsJsonObject()), 0))
			.provenance(in.str("pv"))
			.supersedes(in.str("sup"))
			.note(in.str("n"))
			.createdAt(in.lng("cr"))
			.extra(in.extra())
			.build();
	}

	private static JsonObject node(RecipeNode n)
	{
		Out o = new Out(null);
		o.num("it", n.getItemId());
		o.num("q", n.getQty());
		o.nz("mk", n.getProduced());
		o.nz("oc", n.getOtherCost());
		if (!n.getLegs().isEmpty())
		{
			JsonArray a = new JsonArray();
			n.getLegs().forEach(a::add);
			o.o.add("in", a);
		}
		if (!n.getChildren().isEmpty())
		{
			JsonArray a = new JsonArray();
			n.getChildren().forEach(c -> a.add(node(c)));
			o.o.add("c", a);
		}
		o.str("lo", n.getLeftover());
		o.nz("w", n.getWeight());
		if (!n.getCoProducts().isEmpty())
		{
			JsonArray a = new JsonArray();
			for (RecipeNode.CoProduct c : n.getCoProducts())
			{
				Out co = new Out(null);
				co.num("it", c.getItemId());
				co.num("q", c.getQty());
				co.str("lo", c.getLot());
				co.nz("w", c.getWeight());
				a.add(co.o);
			}
			o.o.add("co", a);
		}
		return o.o;
	}

	private static RecipeNode node(In in, int depth)
	{
		if (depth > RecipeNode.MAX_DEPTH)
		{
			throw new RecordFormatException("recipe tree deeper than " + RecipeNode.MAX_DEPTH);
		}
		RecipeNode.RecipeNodeBuilder b = RecipeNode.builder()
			.itemId(in.reqInt("it"))
			.qty(in.reqLong("q"))
			.produced(in.lngOr("mk", 0))
			.otherCost(in.lngOr("oc", 0))
			.leftover(in.str("lo"))
			.weight(in.lngOr("w", 0));
		JsonElement co = in.raw("co");
		if (co != null)
		{
			if (co.getAsJsonArray().size() > RecipeNode.MAX_CO_PRODUCTS)
			{
				throw new RecordFormatException("more than " + RecipeNode.MAX_CO_PRODUCTS + " co-products");
			}
			for (JsonElement e : co.getAsJsonArray())
			{
				In c = new In(e.getAsJsonObject());
				b.coProduct(new RecipeNode.CoProduct(c.reqInt("it"), c.reqLong("q"), c.str("lo"), c.lngOr("w", 0)));
			}
		}
		JsonElement legs = in.raw("in");
		if (legs != null)
		{
			for (JsonElement e : legs.getAsJsonArray())
			{
				b.leg(e.getAsInt());
			}
		}
		JsonElement children = in.raw("c");
		if (children != null)
		{
			for (JsonElement e : children.getAsJsonArray())
			{
				b.child(node(new In(e.getAsJsonObject()), depth + 1));
			}
		}
		// unknown keys inside a tree node are dropped: nodes have no extra
		return b.build();
	}

	private static JsonObject voidRec(VoidRecord r)
	{
		Out o = new Out(Kinds.VOID);
		o.str("i", r.getTransactionId());
		o.num("a", r.getAt());
		o.str("why", r.getReason());
		o.str("by", r.getBy());
		return o.done(r.getExtra());
	}

	private static VoidRecord voidRec(In in)
	{
		return VoidRecord.builder()
			.transactionId(in.reqStr("i"))
			.at(in.reqLong("a"))
			.reason(in.str("why"))
			.by(in.str("by"))
			.extra(in.extra())
			.build();
	}

	private static JsonObject decision(DecisionRecord r)
	{
		Out o = new Out(Kinds.DECISION);
		o.str("i", r.getId());
		o.str("ac", r.getAccount());
		o.en("ty", r.getType());
		o.en("op", r.getOp());
		o.str("key", r.getKey());
		o.str("r", r.getRef());
		o.num("u0", r.getFrom());
		o.num("u1", r.getTo());
		o.strs("refs", r.getRefs());
		o.str("t", r.getTradeId());
		o.num("it", r.getItemId());
		o.en("pl", r.getPool());
		o.pools("pls", r.getPools());
		o.en("wm", r.getWriteoffMode());
		o.str("why", r.getReason());
		o.en("pm", r.getProducedMode());
		o.num("uv", r.getUnitValue());
		if (r.getTree() != null)
		{
			o.o.add("tree", node(r.getTree()));
		}
		o.num("oc", r.getOtherCost());
		o.str("toac", r.getToAccount());
		o.flag("cas", r.isCascade());
		o.num("sn", r.getSince());
		if (r.getRule() != null)
		{
			o.o.add("rule", rule(r.getRule()));
		}
		o.en("ap", r.getApplyTo());
		o.flag("pin", r.isPinned());
		o.num("rv", r.getRevertedAt());
		o.num("a", r.getMadeAt());
		o.en("src", r.getOrigin());
		o.num("mt", r.getModifiedAt());
		return o.done(r.getExtra());
	}

	private static DecisionRecord decision(In in)
	{
		JsonElement tree = in.raw("tree");
		JsonElement rule = in.raw("rule");
		return DecisionRecord.builder()
			.id(in.str("i"))
			.account(in.str("ac"))
			.type(in.reqEn("ty", DecisionType::fromWire))
			.op(in.en("op", DecisionOp::fromWire))
			.key(in.str("key"))
			.ref(in.str("r"))
			.from(in.lng("u0"))
			.to(in.lng("u1"))
			.refs(in.strs("refs"))
			.tradeId(in.str("t"))
			.itemId(in.integer("it"))
			.pool(in.en("pl", Pool::fromWire))
			.pools(in.pools("pls"))
			.writeoffMode(in.en("wm", WriteoffMode::fromWire))
			.reason(in.str("why"))
			.producedMode(in.en("pm", ProducedMode::fromWire))
			.unitValue(in.lng("uv"))
			.tree(tree == null ? null : node(new In(tree.getAsJsonObject()), 0))
			.otherCost(in.lng("oc"))
			.toAccount(in.str("toac"))
			.cascade(in.flag("cas"))
			.since(in.lng("sn"))
			.rule(rule == null ? null : rule(new In(rule.getAsJsonObject())))
			.applyTo(in.en("ap", ApplyTo::fromWire))
			.pinned(in.flag("pin"))
			.revertedAt(in.lng("rv"))
			.madeAt(in.lngOr("a", 0))
			.origin(in.en("src", Origin::fromWire))
			.modifiedAt(in.lng("mt"))
			.extra(in.extra())
			.build();
	}

	private static JsonObject rule(Rule r)
	{
		Out o = new Out(null);
		if (r.getWhen() != null)
		{
			Rule.Predicate p = r.getWhen();
			Out w = new Out(null);
			if (!p.getItems().isEmpty())
			{
				JsonArray a = new JsonArray();
				p.getItems().forEach(a::add);
				w.o.add("it", a);
			}
			if (p.getBuy() != null)
			{
				w.bool("b", p.getBuy());
			}
			w.num("minq", p.getMinQty());
			w.num("mingp", p.getMinGp());
			w.strs("ac", p.getAccounts());
			w.str("det", p.getDetector());
			o.o.add("when", w.o);
		}
		o.en("pol", r.getPolicy());
		o.en("pl", r.getPool());
		o.pools("pls", r.getPools());
		o.en("pm", r.getProducedMode());
		o.flag("dis", r.isDismiss());
		return o.o;
	}

	private static Rule rule(In in)
	{
		JsonElement when = in.raw("when");
		Rule.Predicate p = null;
		if (when != null)
		{
			In w = new In(when.getAsJsonObject());
			Rule.Predicate.PredicateBuilder pb = Rule.Predicate.builder();
			JsonElement items = w.raw("it");
			if (items != null)
			{
				for (JsonElement e : items.getAsJsonArray())
				{
					pb.item(e.getAsInt());
				}
			}
			p = pb.buy(w.boolOrNull("b"))
				.minQty(w.lng("minq"))
				.minGp(w.lng("mingp"))
				.accounts(w.strs("ac"))
				.detector(w.str("det"))
				.build();
		}
		return Rule.builder()
			.when(p)
			.policy(in.en("pol", PolicyType::fromWire))
			.pool(in.en("pl", Pool::fromWire))
			.pools(in.pools("pls"))
			.producedMode(in.en("pm", ProducedMode::fromWire))
			.dismiss(in.flag("dis"))
			.build();
	}

	private static JsonObject account(AccountRecord r)
	{
		Out o = new Out(Kinds.ACCOUNT);
		o.str("i", r.getId());
		o.str("gm", r.getGame());
		if (!r.getNames().isEmpty())
		{
			JsonArray a = new JsonArray();
			for (AccountRecord.NameSince n : r.getNames())
			{
				JsonArray pair = new JsonArray();
				pair.add(n.getName());
				pair.add(n.getSince());
				a.add(pair);
			}
			o.o.add("names", a);
		}
		o.str("g", r.getGroup());
		o.num("fz", r.getFrozenBefore());
		o.num("mt", r.getModifiedAt());
		return o.done(r.getExtra());
	}

	private static AccountRecord account(In in)
	{
		AccountRecord.AccountRecordBuilder b = AccountRecord.builder()
			.id(in.reqStr("i"))
			.game(in.str("gm"));
		JsonElement names = in.raw("names");
		if (names != null)
		{
			for (JsonElement e : names.getAsJsonArray())
			{
				JsonArray pair = e.getAsJsonArray();
				b.name(new AccountRecord.NameSince(pair.get(0).getAsString(), pair.get(1).getAsLong()));
			}
		}
		return b.group(in.str("g"))
			.frozenBefore(in.lng("fz"))
			.modifiedAt(in.lng("mt"))
			.extra(in.extra())
			.build();
	}

	private static JsonObject group(GroupRecord r)
	{
		Out o = new Out(Kinds.GROUP);
		o.str("i", r.getId());
		o.str("nm", r.getName());
		o.strs("mem", r.getMembers());
		o.flag("del", r.isDeleted());
		o.num("mt", r.getModifiedAt());
		return o.done(r.getExtra());
	}

	private static GroupRecord group(In in)
	{
		return GroupRecord.builder()
			.id(in.reqStr("i"))
			.name(in.str("nm"))
			.members(in.strs("mem"))
			.deleted(in.flag("del"))
			.modifiedAt(in.lng("mt"))
			.extra(in.extra())
			.build();
	}

	private static JsonObject policy(PolicyRecord r)
	{
		Out o = new Out(Kinds.POLICY);
		o.str("i", r.getId());
		o.str("ac", r.getAccount());
		o.num("it", r.getItemId());
		o.en("ty", r.getType());
		o.en("pm", r.getProducedMode());
		o.en("pl", r.getPool());
		o.pools("pls", r.getPools());
		o.num("n", r.getCount());
		o.num("sn", r.getSince());
		o.en("ap", r.getApplyTo());
		o.flag("del", r.isDeleted());
		o.num("mt", r.getModifiedAt());
		return o.done(r.getExtra());
	}

	private static PolicyRecord policy(In in)
	{
		return PolicyRecord.builder()
			.id(in.reqStr("i"))
			.account(in.str("ac"))
			.itemId(in.integer("it"))
			.type(in.reqEn("ty", PolicyType::fromWire))
			.producedMode(in.en("pm", ProducedMode::fromWire))
			.pool(in.en("pl", Pool::fromWire))
			.pools(in.pools("pls"))
			.count(in.lng("n"))
			.since(in.lngOr("sn", 0))
			.applyTo(in.en("ap", ApplyTo::fromWire))
			.deleted(in.flag("del"))
			.modifiedAt(in.lng("mt"))
			.extra(in.extra())
			.build();
	}

	private static JsonObject suggestion(SuggestionRecord r)
	{
		Out o = new Out(Kinds.SUGGESTION);
		o.str("key", r.getKey());
		o.str("det", r.getDetector());
		o.num("it", r.getItemId());
		o.str("ac", r.getAccount());
		o.strs("anc", r.getAnchors());
		o.num("gp", r.getGp());
		o.en("conf", r.getConfidence());
		o.en("src", r.getOrigin());
		o.num("a", r.getCreatedAt());
		if (r.getGuess() != null)
		{
			o.o.add("guess", decision(r.getGuess()));
		}
		return o.done(r.getExtra());
	}

	private static SuggestionRecord suggestion(In in)
	{
		JsonElement guess = in.raw("guess");
		return SuggestionRecord.builder()
			.key(in.reqStr("key"))
			.detector(in.reqStr("det"))
			.itemId(in.reqInt("it"))
			.account(in.str("ac"))
			.anchors(in.strs("anc"))
			.gp(in.lng("gp"))
			.confidence(in.reqEn("conf", Confidence::fromWire))
			.origin(in.en("src", Origin::fromWire))
			.createdAt(in.lngOr("a", 0))
			.guess(guess == null ? null : (DecisionRecord) fromJson(guess.getAsJsonObject()))
			.extra(in.extra())
			.build();
	}

	private static JsonObject header(HeaderRecord r)
	{
		Out o = new Out(Kinds.HEADER);
		o.num("v", r.getVersion());
		o.str("ac", r.getAccount());
		o.str("mo", r.getMonth());
		o.num("cr", r.getCreatedAt());
		o.str("app", r.getApp());
		return o.done(r.getExtra());
	}

	private static HeaderRecord header(In in)
	{
		return HeaderRecord.builder()
			.version(in.reqInt("v"))
			.account(in.str("ac"))
			.month(in.str("mo"))
			.createdAt(in.lngOr("cr", 0))
			.app(in.str("app"))
			.extra(in.extra())
			.build();
	}

	// ------------------------------------------------------------------ helpers

	@SuppressWarnings("deprecation")
	static JsonObject parseObject(String json)
	{
		return new JsonParser().parse(json).getAsJsonObject();
	}

	/** Writes a JSON tree with a stream writer (avoids Gson internals). */
	static void writeElement(JsonWriter out, JsonElement e) throws IOException
	{
		if (e == null || e.isJsonNull())
		{
			out.nullValue();
		}
		else if (e.isJsonObject())
		{
			out.beginObject();
			for (Map.Entry<String, JsonElement> en : e.getAsJsonObject().entrySet())
			{
				out.name(en.getKey());
				writeElement(out, en.getValue());
			}
			out.endObject();
		}
		else if (e.isJsonArray())
		{
			out.beginArray();
			for (JsonElement c : e.getAsJsonArray())
			{
				writeElement(out, c);
			}
			out.endArray();
		}
		else
		{
			JsonPrimitive p = e.getAsJsonPrimitive();
			if (p.isBoolean())
			{
				out.value(p.getAsBoolean());
			}
			else if (p.isNumber())
			{
				out.value(p.getAsNumber());
			}
			else
			{
				out.value(p.getAsString());
			}
		}
	}

	/** Builds one JSON object in key order, omitting nulls and defaults. */
	private static final class Out
	{
		final JsonObject o = new JsonObject();

		Out(String kind)
		{
			if (kind != null)
			{
				o.addProperty("k", kind);
			}
		}

		void str(String key, String v)
		{
			if (v != null)
			{
				o.addProperty(key, v);
			}
		}

		void num(String key, Number v)
		{
			if (v != null)
			{
				o.addProperty(key, v);
			}
		}

		/** A long written only when non-zero. */
		void nz(String key, long v)
		{
			if (v != 0)
			{
				o.addProperty(key, v);
			}
		}

		void bool(String key, boolean v)
		{
			o.addProperty(key, v);
		}

		/** A flag written only when true. */
		void flag(String key, boolean v)
		{
			if (v)
			{
				o.addProperty(key, true);
			}
		}

		void en(String key, WireEnum v)
		{
			if (v != null)
			{
				o.addProperty(key, v.wire());
			}
		}

		void strs(String key, List<String> v)
		{
			if (v != null && !v.isEmpty())
			{
				JsonArray a = new JsonArray();
				v.forEach(a::add);
				o.add(key, a);
			}
		}

		void pools(String key, List<Pool> v)
		{
			if (v != null && !v.isEmpty())
			{
				JsonArray a = new JsonArray();
				v.forEach(p -> a.add(p.wire()));
				o.add(key, a);
			}
		}

		void legs(String key, List<Leg> legs, boolean always)
		{
			if (legs.isEmpty() && !always)
			{
				return;
			}
			JsonArray a = new JsonArray();
			for (Leg l : legs)
			{
				JsonArray t = new JsonArray();
				t.add(l.getRef());
				t.add(l.getFrom());
				t.add(l.getTo());
				a.add(t);
			}
			o.add(key, a);
		}

		JsonObject done(String extra)
		{
			if (extra != null)
			{
				for (Map.Entry<String, JsonElement> e : parseObject(extra).entrySet())
				{
					if (!o.has(e.getKey()))
					{
						o.add(e.getKey(), e.getValue());
					}
				}
			}
			return o;
		}
	}

	/** Reads one JSON object, remembering which keys were used so the rest becomes {@code extra}. */
	private static final class In
	{
		final JsonObject o;
		final Set<String> used = new HashSet<>();

		In(JsonObject o)
		{
			this.o = o;
			used.add("k");
		}

		JsonElement raw(String key)
		{
			used.add(key);
			JsonElement e = o.get(key);
			return e == null || e instanceof JsonNull ? null : e;
		}

		private JsonElement req(String key)
		{
			JsonElement e = raw(key);
			if (e == null)
			{
				throw new RecordFormatException("missing key '" + key + "'");
			}
			return e;
		}

		String str(String key)
		{
			JsonElement e = raw(key);
			return e == null ? null : prim(key, e).getAsString();
		}

		String reqStr(String key)
		{
			return prim(key, req(key)).getAsString();
		}

		Long lng(String key)
		{
			JsonElement e = raw(key);
			return e == null ? null : number(key, e);
		}

		long lngOr(String key, long fallback)
		{
			Long v = lng(key);
			return v == null ? fallback : v;
		}

		long reqLong(String key)
		{
			return number(key, req(key));
		}

		Integer integer(String key)
		{
			Long v = lng(key);
			return v == null ? null : Math.toIntExact(v);
		}

		int reqInt(String key)
		{
			return Math.toIntExact(reqLong(key));
		}

		boolean flag(String key)
		{
			Boolean b = boolOrNull(key);
			return b != null && b;
		}

		boolean reqBool(String key)
		{
			Boolean b = boolOrNull(key);
			if (b == null)
			{
				throw new RecordFormatException("missing key '" + key + "'");
			}
			return b;
		}

		Boolean boolOrNull(String key)
		{
			JsonElement e = raw(key);
			if (e == null)
			{
				return null;
			}
			JsonPrimitive p = prim(key, e);
			if (!p.isBoolean())
			{
				throw new RecordFormatException("'" + key + "' must be a boolean");
			}
			return p.getAsBoolean();
		}

		<E> E en(String key, Function<String, E> lookup)
		{
			String s = str(key);
			if (s == null)
			{
				return null;
			}
			E v = lookup.apply(s);
			if (v == null)
			{
				throw new RecordFormatException("unknown value '" + s + "' for '" + key + "'");
			}
			return v;
		}

		<E> E reqEn(String key, Function<String, E> lookup)
		{
			E v = en(key, lookup);
			if (v == null)
			{
				throw new RecordFormatException("missing key '" + key + "'");
			}
			return v;
		}

		List<String> strs(String key)
		{
			List<String> out = new ArrayList<>();
			JsonElement e = raw(key);
			if (e != null)
			{
				for (JsonElement c : e.getAsJsonArray())
				{
					out.add(c.getAsString());
				}
			}
			return out;
		}

		List<Pool> pools(String key)
		{
			List<Pool> out = new ArrayList<>();
			for (String s : strs(key))
			{
				Pool p = Pool.fromWire(s);
				if (p == null)
				{
					throw new RecordFormatException("unknown pool '" + s + "'");
				}
				out.add(p);
			}
			return out;
		}

		List<Leg> legs(String key)
		{
			List<Leg> out = new ArrayList<>();
			JsonElement e = raw(key);
			if (e != null)
			{
				for (JsonElement c : e.getAsJsonArray())
				{
					JsonArray t = c.getAsJsonArray();
					if (t.size() != 3)
					{
						throw new RecordFormatException("a leg is [ref, from, to]");
					}
					out.add(new Leg(t.get(0).getAsString(), number(key, t.get(1)), number(key, t.get(2))));
				}
			}
			return out;
		}

		String extra()
		{
			JsonObject rest = null;
			for (Map.Entry<String, JsonElement> e : o.entrySet())
			{
				if (!used.contains(e.getKey()))
				{
					if (rest == null)
					{
						rest = new JsonObject();
					}
					rest.add(e.getKey(), e.getValue());
				}
			}
			return rest == null ? null : rest.toString();
		}

		private static JsonPrimitive prim(String key, JsonElement e)
		{
			if (!e.isJsonPrimitive())
			{
				throw new RecordFormatException("'" + key + "' must be a scalar");
			}
			return e.getAsJsonPrimitive();
		}

		private static long number(String key, JsonElement e)
		{
			JsonPrimitive p = prim(key, e);
			if (!p.isNumber())
			{
				throw new RecordFormatException("'" + key + "' must be a number");
			}
			String s = p.getAsString();
			try
			{
				return Long.parseLong(s);
			}
			catch (NumberFormatException ex)
			{
				throw new RecordFormatException("'" + key + "' must be an integer, got " + s);
			}
		}
	}
}
