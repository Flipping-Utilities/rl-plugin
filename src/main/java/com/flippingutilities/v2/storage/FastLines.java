package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.ProducedMode;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.TxState;
import com.flippingutilities.v2.model.WriteoffMode;

/**
 * Decodes the kinds that make up nearly every journal line (trades, fills, transactions, decisions) straight from the
 * text: several times faster than the JSON tree the general decoder builds, which is most of the time of a journal read.
 *
 * <p>It is only a shortcut: {@link #decode} returns null for any line that isn't exactly what {@link
 * com.flippingutilities.v2.model.RecordCodec} writes (an escape, a key it doesn't know, a repeated or missing key, a
 * damaged line), and {@link JournalLines#decode} then decodes it the general way. So a line never means something else
 * here, and a field missing here only costs speed ({@code FastLinesTest} fails then: a field added to one of these
 * records goes into the codec and into this class).
 */
final class FastLines
{
	private static final TradeState[] TRADE_STATES = TradeState.values();
	private static final Quality[] QUALITIES = Quality.values();
	private static final TxKind[] TX_KINDS = TxKind.values();
	private static final TxState[] TX_STATES = TxState.values();
	private static final Method[] METHODS = Method.values();
	private static final Pool[] POOLS = Pool.values();
	private static final WriteoffMode[] WRITEOFFS = WriteoffMode.values();
	private static final ProducedMode[] PRODUCED = ProducedMode.values();
	private static final DecisionType[] DECISION_TYPES = DecisionType.values();
	private static final DecisionOp[] DECISION_OPS = DecisionOp.values();
	private static final ApplyTo[] APPLY_TO = ApplyTo.values();
	private static final Origin[] ORIGINS = Origin.values();

	// keys of two characters and more, packed like LineCursor reads them (constants: they are switch labels)
	private static final int A0 = 'a' << 7 | '0', A1 = 'a' << 7 | '1', AC = 'a' << 7 | 'c', AP = 'a' << 7 | 'p',
		CO = 'c' << 7 | 'o', CR = 'c' << 7 | 'r', IN = 'i' << 7 | 'n', IT = 'i' << 7 | 't', LO = 'l' << 7 | 'o',
		MK = 'm' << 7 | 'k', MT = 'm' << 7 | 't', OA = 'o' << 7 | 'a', OC = 'o' << 7 | 'c', OP = 'o' << 7 | 'p',
		PF = 'p' << 7 | 'f', PL = 'p' << 7 | 'l', PM = 'p' << 7 | 'm', PR = 'p' << 7 | 'r', PV = 'p' << 7 | 'v',
		QL = 'q' << 7 | 'l', RT = 'r' << 7 | 't', RV = 'r' << 7 | 'v', SA = 's' << 7 | 'a', SL = 's' << 7 | 'l', SN = 's' << 7 | 'n',
		SP = 's' << 7 | 'p', ST = 's' << 7 | 't', TK = 't' << 7 | 'k', TX = 't' << 7 | 'x', TY = 't' << 7 | 'y',
		U0 = 'u' << 7 | '0', U1 = 'u' << 7 | '1', UV = 'u' << 7 | 'v', WM = 'w' << 7 | 'm',
		CAS = ('c' << 7 | 'a') << 7 | 's', DEL = ('d' << 7 | 'e') << 7 | 'l', EST = ('e' << 7 | 's') << 7 | 't',
		KEY = ('k' << 7 | 'e') << 7 | 'y', OUT = ('o' << 7 | 'u') << 7 | 't', PIN = ('p' << 7 | 'i') << 7 | 'n',
		PLS = ('p' << 7 | 'l') << 7 | 's', SRC = ('s' << 7 | 'r') << 7 | 'c', SUP = ('s' << 7 | 'u') << 7 | 'p',
		WHY = ('w' << 7 | 'h') << 7 | 'y',
		REFS = (('r' << 7 | 'e') << 7 | 'f') << 7 | 's', TOAC = (('t' << 7 | 'o') << 7 | 'a') << 7 | 'c',
		TREE = (('t' << 7 | 'r') << 7 | 'e') << 7 | 'e',
		META_ARRIVAL = '@' << 7 | 'a', META_ITEMS = '@' << 7 | 'i', META_REMOTE = '@' << 7 | 's';

	private final LineCursor c;
	/** Keys read so far, one bit each: a repeated key and a missing one both go to the general decoder. */
	private long seen;
	private Long arrival;
	private int[] items;
	private boolean remote;

	private FastLines(LineCursor c)
	{
		this.c = c;
	}

	/** The decoded line, or null when the general decoder has to read it. */
	static JournalLines.Decoded decode(String line)
	{
		// {"k":"t", : the codec writes the kind first
		if (line.length() < 10 || !line.startsWith("{\"k\":\"") || line.charAt(7) != '"')
		{
			return null;
		}
		FastLines f = new FastLines(new LineCursor(line, 8));
		try
		{
			LedgerRecord r = f.record(line.charAt(6));
			if (r == null || !f.c.atEnd())
			{
				return null;
			}
			return new JournalLines.Decoded(r, f.arrival != null ? f.arrival : JournalLines.naturalTime(r),
				f.items != null ? JournalLines.sorted(f.items) : JournalLines.derivedItems(r), f.remote);
		}
		catch (LineCursor.Unusual | IndexOutOfBoundsException e)
		{
			return null;
		}
	}

	private LedgerRecord record(char kind)
	{
		switch (kind)
		{
			case 't':
				return trade();
			case 'f':
				return fill();
			case 'x':
				return transaction();
			case 'd':
				return decision();
			default:
				return null;
		}
	}

	/** Marks a key read (the general decoder keeps the last value of a repeated one). */
	private void once(int bit)
	{
		if ((seen & 1L << bit) != 0)
		{
			throw LineCursor.Unusual.INSTANCE;
		}
		seen |= 1L << bit;
	}

	private void require(long bits)
	{
		if ((seen & bits) != bits)
		{
			throw LineCursor.Unusual.INSTANCE;
		}
	}

	private static long bits(int... bits)
	{
		long out = 0;
		for (int b : bits)
		{
			out |= 1L << b;
		}
		return out;
	}

	/** Storage metadata ({@code @a}, {@code @i}, {@code @s}); any other key is unknown here. */
	private void meta(int key)
	{
		switch (key)
		{
			case META_ARRIVAL: once(60); arrival = c.num(); break;
			case META_ITEMS: once(61); items = c.integers(); break;
			case META_REMOTE: once(62); remote = c.integer() == 1; break;
			default: throw LineCursor.Unusual.INSTANCE;
		}
	}

	/** The one key outside the records that the 1.x converter writes ({@code est}), as the record's {@code extra}. */
	private String estimated()
	{
		if (c.num() != 1)
		{
			throw LineCursor.Unusual.INSTANCE;
		}
		return "{\"est\":1}";
	}

	private static final long TRADE_REQUIRED = bits(0, 2, 3, 6, 7, 8, 9, 10, 11);

	private TradeRecord trade()
	{
		TradeRecord.TradeRecordBuilder b = TradeRecord.builder();
		for (int key = c.nextKey(); key != LineCursor.END; key = c.nextKey())
		{
			switch (key)
			{
				case 'i': once(0); b.id(c.str()); break;
				case AC: once(1); b.account(c.str()); break;
				case IT: once(2); b.itemId(c.integer()); break;
				case 'b': once(3); b.buy(c.bool()); break;
				case SL: once(4); b.slot(c.integer()); break;
				case 'p': once(5); b.offerPrice(c.num()); break;
				case 'q': once(6); b.totalQty(c.num()); break;
				case 'f': once(7); b.filledQty(c.num()); break;
				case SP: once(8); b.spent(c.num()); break;
				case ST: once(9); b.state(c.en(TRADE_STATES)); break;
				case 'c': once(10); b.createdAt(c.num()); break;
				case 'u': once(11); b.updatedAt(c.num()); break;
				case TK: once(12); b.ticksToFirstFill(c.integer()); break;
				case SRC: once(13); b.source(c.str("plugin", "import", "site")); break;
				case 'n': once(14); b.note(c.str()); break;
				case 'x': once(15); b.excluded(c.bool()); break;
				case DEL: once(16); b.deleted(c.bool()); break;
				case PL: once(17); b.pool(c.en(POOLS)); break;
				case MT: once(18); b.modifiedAt(c.num()); break;
				case EST: once(19); b.extra(estimated()); break;
				case SA: once(20); b.sameAs(c.str()); break;
				default: meta(key);
			}
		}
		require(TRADE_REQUIRED);
		return b.build();
	}

	private static final int FILL_AT_MAX = 8;
	private static final long FILL_REQUIRED = bits(0, 1, 3, 4, 5, 6, 7, 9);

	private FillRecord fill()
	{
		FillRecord.FillRecordBuilder b = FillRecord.builder();
		long atMin = 0;
		long atMax = 0;
		for (int key = c.nextKey(); key != LineCursor.END; key = c.nextKey())
		{
			switch (key)
			{
				case 't': once(0); b.tradeId(c.str()); break;
				case 's': once(1); b.seq(c.integer()); break;
				case AC: once(2); b.account(c.str()); break;
				case IT: once(3); b.itemId(c.integer()); break;
				case 'b': once(4); b.buy(c.bool()); break;
				case 'q': once(5); b.qty(c.num()); break;
				case SP: once(6); b.spent(c.num()); break;
				case A0: once(7); atMin = c.num(); break;
				case A1: once(FILL_AT_MAX); atMax = c.num(); break;
				case QL: once(9); b.quality(c.en(QUALITIES)); break;
				case EST: once(10); b.extra(estimated()); break;
				default: meta(key);
			}
		}
		require(FILL_REQUIRED);
		// a1 is left out when it equals a0
		return b.atMin(atMin).atMax((seen & 1L << FILL_AT_MAX) != 0 ? atMax : atMin).build();
	}

	private static final long TRANSACTION_REQUIRED = bits(0, 3, 5, 17);

	private TransactionRecord transaction()
	{
		TransactionRecord.TransactionRecordBuilder b = TransactionRecord.builder();
		for (int key = c.nextKey(); key != LineCursor.END; key = c.nextKey())
		{
			switch (key)
			{
				case 'i': once(0); b.id(c.str()); break;
				case AC: once(1); b.account(c.str()); break;
				case 'g': once(2); b.group(c.str()); break;
				case TY: once(3); b.type(c.en(TX_KINDS)); break;
				case ST: once(4); b.state(c.en(TX_STATES)); break;
				case 'm': once(5); b.method(c.en(METHODS)); break;
				case PL: once(6); b.pool(c.en(POOLS)); break;
				case IN: once(7); for (boolean m = c.firstElement(); m; m = c.nextElement()) { b.input(leg()); } break;
				case OUT: once(8); for (boolean m = c.firstElement(); m; m = c.nextElement()) { b.output(leg()); } break;
				case MK: once(9); for (boolean m = c.firstElement(); m; m = c.nextElement()) { b.make(leg()); } break;
				case 'c': once(10); b.cost(c.num()); break;
				case PR: once(11); b.proceeds(c.num()); break;
				case TX: once(12); b.tax(c.num()); break;
				case OC: once(13); b.otherCost(c.num()); break;
				case RT: once(14); b.retained(c.num()); break;
				case PF: once(15); b.profit(c.num()); break;
				case OA: once(16); b.openedAt(c.num()); break;
				case 'a': once(17); b.closedAt(c.num()); break;
				case WM: once(18); b.writeoffMode(c.en(WRITEOFFS)); break;
				case WHY: once(19); b.reason(c.str()); break;
				case PM: once(20); b.producedMode(c.en(PRODUCED)); break;
				case UV: once(21); b.unitValue(c.num()); break;
				case TREE: once(22); b.tree(node(0)); break;
				case PV: once(23); b.provenance(c.str("fifo@1", "legacy@1", "migration@1", "fresh@1")); break;
				case SUP: once(24); b.supersedes(c.str()); break;
				case 'n': once(25); b.note(c.str()); break;
				case CR: once(26); b.createdAt(c.num()); break;
				default: meta(key);
			}
		}
		require(TRANSACTION_REQUIRED);
		return b.build();
	}

	private Leg leg()
	{
		c.expect('[');
		String ref = c.str();
		c.expect(',');
		long from = c.num();
		c.expect(',');
		long to = c.num();
		c.expect(']');
		return new Leg(ref, from, to);
	}

	private static final long DECISION_REQUIRED = bits(2);

	/** Every decision but the few with a {@code rule}, which are left to the general decoder. */
	private DecisionRecord decision()
	{
		DecisionRecord.DecisionRecordBuilder b = DecisionRecord.builder();
		for (int key = c.nextKey(); key != LineCursor.END; key = c.nextKey())
		{
			switch (key)
			{
				case 'i': once(0); b.id(c.str()); break;
				case AC: once(1); b.account(c.str()); break;
				case TY: once(2); b.type(c.en(DECISION_TYPES)); break;
				case OP: once(3); b.op(c.en(DECISION_OPS)); break;
				case KEY: once(4); b.key(c.str()); break;
				case 'r': once(5); b.ref(c.str()); break;
				case U0: once(6); b.from(c.num()); break;
				case U1: once(7); b.to(c.num()); break;
				case REFS: once(8); for (boolean m = c.firstElement(); m; m = c.nextElement()) { b.addRef(c.str()); } break;
				case 't': once(9); b.tradeId(c.str()); break;
				case IT: once(10); b.itemId(c.integer()); break;
				case PL: once(11); b.pool(c.en(POOLS)); break;
				case PLS: once(12); for (boolean m = c.firstElement(); m; m = c.nextElement()) { b.addPool(c.en(POOLS)); } break;
				case WM: once(13); b.writeoffMode(c.en(WRITEOFFS)); break;
				case WHY: once(14); b.reason(c.str()); break;
				case PM: once(15); b.producedMode(c.en(PRODUCED)); break;
				case UV: once(16); b.unitValue(c.num()); break;
				case TREE: once(17); b.tree(node(0)); break;
				case OC: once(18); b.otherCost(c.num()); break;
				case TOAC: once(19); b.toAccount(c.str()); break;
				case CAS: once(20); b.cascade(c.bool()); break;
				case SN: once(21); b.since(c.num()); break;
				case AP: once(22); b.applyTo(c.en(APPLY_TO)); break;
				case PIN: once(23); b.pinned(c.bool()); break;
				case RV: once(24); b.revertedAt(c.num()); break;
				case 'a': once(25); b.madeAt(c.num()); break;
				case SRC: once(26); b.origin(c.en(ORIGINS)); break;
				case MT: once(27); b.modifiedAt(c.num()); break;
				default: meta(key);
			}
		}
		require(DECISION_REQUIRED);
		return b.build();
	}

	private static final long NODE_REQUIRED = bits(0, 1);

	/** A recipe tree. {@link #seen} counts the keys of one object at a time: the outer one's come back at the end. */
	private RecipeNode node(int depth)
	{
		if (depth > RecipeNode.MAX_DEPTH)
		{
			throw LineCursor.Unusual.INSTANCE; // the general decoder refuses it
		}
		long outer = seen;
		seen = 0;
		RecipeNode.RecipeNodeBuilder b = RecipeNode.builder();
		int coProducts = 0;
		for (int key = c.firstKey(); key != LineCursor.END; key = c.nextKey())
		{
			switch (key)
			{
				case IT: once(0); b.itemId(c.integer()); break;
				case 'q': once(1); b.qty(c.num()); break;
				case MK: once(2); b.produced(c.num()); break;
				case OC: once(3); b.otherCost(c.num()); break;
				case IN: once(4); for (boolean m = c.firstElement(); m; m = c.nextElement()) { b.leg(c.integer()); } break;
				case 'c': once(5); for (boolean m = c.firstElement(); m; m = c.nextElement()) { b.child(node(depth + 1)); } break;
				case LO: once(6); b.leftover(c.str()); break;
				case 'w': once(7); b.weight(c.num()); break;
				case CO:
					once(8);
					for (boolean m = c.firstElement(); m; m = c.nextElement())
					{
						if (++coProducts > RecipeNode.MAX_CO_PRODUCTS)
						{
							throw LineCursor.Unusual.INSTANCE; // refused as well
						}
						b.coProduct(coProduct());
					}
					break;
				default: throw LineCursor.Unusual.INSTANCE;
			}
		}
		require(NODE_REQUIRED);
		seen = outer;
		return b.build();
	}

	private RecipeNode.CoProduct coProduct()
	{
		long outer = seen;
		seen = 0;
		int item = 0;
		long qty = 0;
		String lot = null;
		long weight = 0;
		for (int key = c.firstKey(); key != LineCursor.END; key = c.nextKey())
		{
			switch (key)
			{
				case IT: once(0); item = c.integer(); break;
				case 'q': once(1); qty = c.num(); break;
				case LO: once(2); lot = c.str(); break;
				case 'w': once(3); weight = c.num(); break;
				default: throw LineCursor.Unusual.INSTANCE;
			}
		}
		require(NODE_REQUIRED);
		seen = outer;
		return new RecipeNode.CoProduct(item, qty, lot, weight);
	}
}
