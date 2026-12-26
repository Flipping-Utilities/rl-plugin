package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.ledger.LegacyFreeze;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.migration.KeptRecipe;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.Migrator;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.Dirs;
import com.flippingutilities.v2.storage.JournalBuilder;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.v1.LeftOutTrades;
import com.flippingutilities.v2.storage.v1.V1Archive;
import com.flippingutilities.v2.storage.v1.V1BackupFile;
import com.flippingutilities.v2.storage.v1.V1Files;
import com.flippingutilities.v2.storage.v1.V1Source;
import com.flippingutilities.v2.storage.v1.V1Sync;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.runelite.client.util.Filepath;

/**
 * An account gives back the 1.x file it took over ({@link V2Runtime#unclaim}; docs/v2/w3-migration.md, "Taking it back"): which of its
 * trades go, and what is left to do with the file once the account's history without them is in place.
 * <p>
 * Trades are told by their ids, never by time. Of the file's trades those stay that the account had before (they are in its folder from
 * then), and an order that went on in 2.0.
 */
final class GivenBack
{
	/** In {@link AccountState#gaveBack}, next to the claim's {@code file} and {@code original}: the folder from right before. */
	static final String WAS = "was";
	private static final String COPY = "copy";

	final JsonObject claim;
	/** How many units the file has of each of its trades, by the id the trade has here. */
	private final Map<String, Long> inFile = new HashMap<>();
	/** The ids the file has -> those of their trades. */
	private final Map<String, String> ids = new HashMap<>();
	/** The ids orders have here that osrs.cloud had under others ({@link OldOrders}): the file's -> the site's. */
	private final Map<String, String> taken;
	/** The trades the account had before it took the file over. */
	private final Set<String> before = new HashSet<>();
	/** 1.x's results it had before, without what a move on osrs.cloud added to their ids. */
	private final Set<String> resultsBefore = new HashSet<>();
	/** What those say that name no trades: a result has another id once its sale has. */
	private final Set<String> numbersBefore = new HashSet<>();
	/** The sales the account had in 1.x's recipe flips before, and those the file has in them. */
	private final Set<String> recipesBefore = new HashSet<>(), recipesInFile = new HashSet<>();
	/** Orders of the file that went on in 2.0. */
	private final Set<String> wentOn = new HashSet<>();
	/** The file's ids of orders 2.0 had begun under its own ({@code V1Sync.ALIASES}): those trades stay. */
	private final Set<String> under2;
	/** The account's own 1.x file, null: it has none. It is read without the trades that go. */
	private String own;
	/** What the claim kept of the file the account had by then: that is read, and what 1.x saved since is known. Null: it had none. */
	private Filepath ownCopy;
	private long size;
	private long mtime;
	/** The name the claim gave the file, while it lies there as it was: null otherwise. */
	private String named;
	/** How the account's own file was upgraded before the claim. */
	private MigrationMode mode = MigrationMode.RECALC;
	/** 2.0 had picked that mode. */
	private boolean auto;
	/** The account's freeze cutover before the claim, 0: none. */
	private long frozenBefore;
	/** The player had confirmed that upgrade, and when (0: 2.0 had). */
	private boolean confirmed;
	private long confirmedByUserAt;

	private GivenBack(JsonObject claim, Set<String> under2, Map<String, String> taken)
	{
		this.claim = claim;
		this.under2 = under2;
		this.taken = taken;
	}

	private void has(String id, long units)
	{
		String trade = under2.contains(id) ? id : taken.getOrDefault(id, id);
		ids.put(id, trade);
		inFile.merge(trade, units, Math::max);
	}

	/**
	 * Reads the kept copy of the file and the account's folder from before: not on the ledger thread.
	 *
	 * @param link   the 1.x file the account is linked to now, or null
	 * @param under2 the file's ids of orders 2.0 had begun under its own ({@code V1Sync.ALIASES})
	 * @param taken  {@code V1Sync.takenIds}
	 */
	static GivenBack read(ProfileStore profile, JsonObject claim, String link, Set<String> under2, Map<String, String> taken) throws IOException
	{
		String file = claim.get("file").getAsString();
		String original = claim.get("original").getAsString();
		Filepath root = profile.gameRoot();
		V1Source copy = V1Archive.originalSource(root, file, original);
		Filepath was = claim.has("was") ? profile.accountsDir().joinSegment(claim.get("was").getAsString()) : null;
		Filepath ownCopy = claim.has(Claims.OWN) ? V1Archive.ownCopy(root, claim.get(Claims.OWN).getAsString()) : null;
		if (!copy.getFile().exists() || was != null && !was.exists() || ownCopy != null && !ownCopy.exists())
		{
			throw new IllegalStateException("The data needed to take this history out again is gone from this computer. Nothing changed.");
		}
		GivenBack b = new GivenBack(claim, under2, taken);
		copy.orders().forEach(b::has);
		new V1BackupFile.Content(copy).soldInRecipes().forEach(id -> b.recipesInFile.add(b.ids.getOrDefault(id, id)));
		b.ownCopy = ownCopy;
		boolean isCopy = claim.has(COPY) && claim.get(COPY).getAsBoolean();
		// (a file of its own that said nothing at the claim says nothing now either, and somebody else's can have the name since: what came
		// from it is in the account's folder)
		Filepath now = link == null || isCopy && claim.has(Claims.WITHOUT_OWN) ? null : root.joinSegment(link);
		if (now != null && now.exists())
		{
			if (!isCopy && link.equals(file))
			{
				// it has the account's own name: nothing to put back but the file
				b.named = null;
			}
			else if (!isCopy && V1Archive.isOriginal(root, original, now))
			{
				b.named = link;
			}
			else
			{
				b.own = link;
				b.size = now.size();
				b.mtime = now.getLastModifiedTime().toMillis();
			}
		}
		if (!file.equals(b.own) && !V1Archive.isOriginal(root, original, root.joinSegment(file)) && holds(root, file, file, original))
		{
			// a 1.x client that had it open saved it again: whatever is new in it goes along with it
			new V1Source(file, root.joinSegment(file)).orders().forEach(b::has);
		}
		if (was != null)
		{
			try (AccountStore s = AccountStore.open(profile.accountsDir(), was.getFileName(), profile.options()))
			{
				// (not what it had given back by then: it can have taken the same file over before)
				Map<String, TradeRecord> latest = new HashMap<>();
				Set<String> voided = new HashSet<>();
				// (its state only gets the record at a login: before one, it doesn't say from when 2.0 counts)
				AccountRecord[] acct = {null};
				Set<Long> dead = JournalLedgerStore.deadIn(s);
				s.loadAll(e ->
				{
					if (e.getRecord() instanceof AccountRecord && !dead.contains(e.getPosition()))
					{
						acct[0] = LegacyFreeze.latest((AccountRecord) e.getRecord(), acct[0]);
					}
					if (e.getRecord() instanceof TradeRecord)
					{
						TradeRecord t = (TradeRecord) e.getRecord();
						latest.merge(t.getId(), t, (x, y) -> Edits.markedAt(x) > Edits.markedAt(y) ? x : y);
					}
					else if (e.getRecord() instanceof DecisionRecord && ((DecisionRecord) e.getRecord()).getOp() == DecisionOp.RECIPE)
					{
						b.hadRecipe(((DecisionRecord) e.getRecord()).getRef());
					}
					else if (e.getRecord() instanceof TransactionRecord && ((TransactionRecord) e.getRecord()).getMethod() == Method.LEGACY)
					{
						TransactionRecord x = (TransactionRecord) e.getRecord();
						b.resultsBefore.add(x.getId());
						if (x.getType() == TxKind.RECIPE)
						{
							x.getOutputs().forEach(l -> b.hadRecipe(l.getRef()));
						}
						if (!taken.isEmpty() && x.getInputs().isEmpty() && x.getOutputs().isEmpty())
						{
							b.numbersBefore.add(SharedTrades.numbersOf(x));
						}
					}
					else if (e.getRecord() instanceof VoidRecord)
					{
						voided.add(((VoidRecord) e.getRecord()).getTransactionId());
					}
				});
				latest.values().stream().filter(t -> !t.isGivenBack()).forEach(t -> b.before.add(taken.getOrDefault(t.getId(), t.getId())));
				b.resultsBefore.removeAll(voided);
				new ArrayList<>(b.resultsBefore).forEach(id -> b.resultsBefore.add(LedgerSync.upgradeId(id)));
				JsonObject linked = s.state().v1();
				if (b.own == null && ownCopy != null && linked != null && linked.has("file"))
				{
					b.own = linked.get("file").getAsString(); // (it was gone when the account took the other one over)
				}
				JsonObject m = s.state().section("migration");
				for (JsonElement k : m.has(Migrator.RECIPES) ? m.getAsJsonArray(Migrator.RECIPES) : new JsonArray())
				{
					KeptRecipe.fromJson(k.getAsJsonObject()).getSold().values().forEach(sales -> sales.keySet().forEach(id -> b.hadRecipe(Refs.fill(id, 0))));
				}
				b.mode = m.has(Migrator.MODE) ? MigrationMode.fromWire(m.get(Migrator.MODE).getAsString()) : MigrationMode.RECALC;
				b.auto = m.has(Migrator.AUTO) && m.get(Migrator.AUTO).getAsBoolean();
				b.confirmed = m.has(V1Sync.CONFIRMED_AT);
				b.confirmedByUserAt = !b.confirmed || m.has(V1Sync.CONFIRMED_BY_2) ? 0 : m.get(V1Sync.CONFIRMED_AT).getAsLong();
				b.frozenBefore = acct[0] == null || acct[0].getFrozenBefore() == null ? 0 : acct[0].getFrozenBefore();
			}
		}
		return b;
	}

	private void hadRecipe(String sale)
	{
		if (Refs.isFill(sale))
		{
			recipesBefore.add(taken.getOrDefault(Refs.id(sale), Refs.id(sale)));
		}
	}

	/** A recipe flip of the file: it has trades that go, or the account knows it only since it took the file over. */
	boolean gives(KeptRecipe k)
	{
		return k.units().keySet().stream().anyMatch(this::goes) || k.getSold().values().stream().flatMap(sales -> sales.keySet().stream()).anyMatch(this::flipIsNew);
	}

	/** Only the file has recipe flips of this sale, also when the account has the sale itself in its own file. */
	private boolean flipIsNew(String sale)
	{
		return recipesInFile.contains(sale) && !recipesBefore.contains(sale);
	}

	private boolean hadResult(TransactionRecord x)
	{
		return resultsBefore.contains(LedgerSync.isMadeAgain(x.getId()) ? x.getId() : LedgerSync.upgradeId(x.getId()))
			|| numbersBefore.contains(SharedTrades.numbersOf(x));
	}

	String own()
	{
		return own;
	}

	/** The history the account goes back to, with the trades that go still in it. */
	V1Source source(ProfileStore profile)
	{
		return ownCopy == null ? V1Source.file(profile, own) : new V1Source(own, ownCopy);
	}

	MigrationMode mode()
	{
		return own == null ? MigrationMode.RECALC : mode;
	}

	boolean auto()
	{
		return auto;
	}

	long frozenBefore()
	{
		return own == null ? 0 : frozenBefore;
	}

	boolean confirmed()
	{
		return own != null && confirmed;
	}

	long confirmedByUserAt()
	{
		return confirmedByUserAt;
	}

	/** 1.x saved the account's own file since it was read here. */
	boolean isStale(ProfileStore profile) throws IOException
	{
		if (own == null || ownCopy != null)
		{
			return false;
		}
		Filepath f = profile.gameRoot().joinSegment(own);
		return !f.exists() || f.size() != size || f.getLastModifiedTime().toMillis() != mtime;
	}

	/** The account had trades of the file before it took it over: from its own 1.x file, or from another PC that had given it this one. */
	boolean hadSome()
	{
		return inFile.keySet().stream().anyMatch(before::contains);
	}

	/** The account gave these back once ({@link TradeRecord#wasGivenBack}), so it had them from this file, whichever PC took it over first. */
	void notItsOwn(Set<String> gaveBack)
	{
		before.removeIf(id -> inFile.containsKey(id) && gaveBack.contains(id));
	}

	/**
	 * What osrs.cloud has to hear still ({@link LedgerSync#GIVES_BACK}): it goes along when the account's history is replaced by an older one,
	 * or the next pull would bring the trades back, and nothing here would know that they came from a claim.
	 */
	static List<StoredRecord> owed(AccountStore account) throws IOException
	{
		List<StoredRecord> out = new ArrayList<>();
		JsonObject sync = account.state().json().has(LedgerSync.SECTION) ? account.state().section(LedgerSync.SECTION) : null;
		if (sync == null || !sync.has(LedgerSync.GIVES_BACK))
		{
			return out;
		}
		Map<String, StoredRecord> latest = new LinkedHashMap<>(), voids = new LinkedHashMap<>();
		Set<String> results = new HashSet<>();
		account.loadAll(e ->
		{
			LedgerRecord r = e.getRecord();
			StoredRecord s = StoredRecord.of(e.getArrivedAt(), e.getItems(), r);
			if (r instanceof TradeRecord)
			{
				latest.merge("t" + ((TradeRecord) r).getId(), s,
					(x, y) -> Edits.markedAt((TradeRecord) x.getRecord()) > Edits.markedAt((TradeRecord) y.getRecord()) ? x : y);
			}
			else if (r instanceof DecisionRecord)
			{
				latest.merge("d" + ((DecisionRecord) r).getId(), s, (x, y) -> Edits.changedAt(x.getRecord()) > Edits.changedAt(y.getRecord()) ? x : y);
			}
			else if (r instanceof VoidRecord)
			{
				voids.put(((VoidRecord) r).getTransactionId(), s);
			}
			else if (r instanceof TransactionRecord)
			{
				results.add(((TransactionRecord) r).getId());
			}
		});
		voids.keySet().removeAll(results); // (those are about what this history has: the older one has its own)
		out.addAll(voids.values());
		for (StoredRecord s : latest.values())
		{
			if (s.getRecord() instanceof TradeRecord ? ((TradeRecord) s.getRecord()).isGivenBack() : ((DecisionRecord) s.getRecord()).isGivenBack())
			{
				out.add(s);
			}
		}
		return out;
	}

	/** Told every line of a trade before {@link #goes} is asked. True when it turns out that this one stays. */
	boolean stays(TradeRecord t)
	{
		Long units = inFile.get(t.getId());
		return units != null && t.getFilledQty() > units && !before.contains(t.getId()) && wentOn.add(t.getId());
	}

	boolean goes(String tradeId)
	{
		return inFile.containsKey(tradeId) && !before.contains(tradeId) && !wentOn.contains(tradeId);
	}

	/** A choice about a trade that goes, or what the upgrade made of a recipe flip that does. */
	boolean isAbout(LedgerRecord choice)
	{
		DecisionRecord d = choice instanceof DecisionRecord ? (DecisionRecord) choice : null;
		return CarriedChoices.trades(choice).stream().anyMatch(this::goes)
			|| d != null && d.getOp() == DecisionOp.RECIPE && !CarriedChoices.isPlayers(d) && Refs.isFill(d.getRef()) && flipIsNew(Refs.id(d.getRef()));
	}

	Set<String> going()
	{
		Set<String> out = new HashSet<>(inFile.keySet());
		out.removeIf(id -> !goes(id));
		return out;
	}

	/**
	 * The trades that go, for the site and the player's other PCs: deleted, and free for another account. Each line comes right after
	 * the one it is about, in the same month: the months opened at a start stay as small as they are. The site voids the results that
	 * use these trades. What 1.x counted without any units names none, so those are voided here.
	 *
	 * @param folder the account's, moved aside
	 */
	void write(ProfileStore profile, Filepath folder, JournalBuilder to, long now) throws IOException
	{
		try (AccountStore s = AccountStore.open(profile.accountsDir(), folder.getFileName(), profile.options()))
		{
			Map<String, JournalEntry> numbers = new LinkedHashMap<>(), choices = new LinkedHashMap<>();
			Set<String> voided = new HashSet<>();
			// by trade: the line that knows most of the order, how much that is, and when any of them was marked last
			Map<String, long[]> best = new HashMap<>();
			s.loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord && goes(((TradeRecord) e.getRecord()).getId()))
				{
					TradeRecord t = (TradeRecord) e.getRecord();
					long[] b = best.computeIfAbsent(t.getId(), k -> new long[]{-1, -1, -1, 0});
					if (t.getFilledQty() > b[1] || t.getFilledQty() == b[1] && t.getUpdatedAt() >= b[2])
					{
						b[0] = e.getPosition();
						b[1] = t.getFilledQty();
						b[2] = t.getUpdatedAt();
					}
					b[3] = Math.max(b[3], Edits.markedAt(t));
				}
				else if (e.getRecord() instanceof DecisionRecord && isAbout(e.getRecord()))
				{
					choices.merge(((DecisionRecord) e.getRecord()).getId(), e,
						(x, y) -> Edits.changedAt(x.getRecord()) > Edits.changedAt(y.getRecord()) ? x : y);
				}
				else if (e.getRecord() instanceof VoidRecord)
				{
					voided.add(((VoidRecord) e.getRecord()).getTransactionId());
				}
				else if (e.getRecord() instanceof TransactionRecord)
				{
					TransactionRecord x = (TransactionRecord) e.getRecord();
					// (or is of a recipe flip that goes while its trades stay)
					if (x.getMethod() == Method.LEGACY && !hadResult(x) && (x.getInputs().isEmpty() && x.getOutputs().isEmpty()
						|| x.getType() == TxKind.RECIPE && x.getOutputs().stream().anyMatch(l -> Refs.isFill(l.getRef()) && flipIsNew(Refs.id(l.getRef())))))
					{
						numbers.put(x.getId(), e);
					}
				}
			});
			s.loadAll(e ->
			{
				long[] b = e.getRecord() instanceof TradeRecord ? best.get(((TradeRecord) e.getRecord()).getId()) : null;
				if (b != null && b[0] == e.getPosition())
				{
					to.add(((TradeRecord) e.getRecord()).givenBack(Math.max(now, b[3] + 1)), e.getArrivedAt() + 1, e.getItems());
				}
			});
			for (JournalEntry c : choices.values())
			{
				DecisionRecord d = (DecisionRecord) c.getRecord();
				if (!d.isGivenBack())
				{
					// they are the account's word on trades another one can have now. (Also one the player took back: 1.x's recipe flip is there
					// again when the account takes the file over once more)
					to.add(d.givenBack(Math.max(now, Edits.changedAt(d) + 1)), c.getArrivedAt() + 1, c.getItems());
				}
			}
			for (Map.Entry<String, JournalEntry> n : numbers.entrySet())
			{
				if (!voided.contains(n.getKey()))
				{
					to.add(VoidRecord.builder().transactionId(n.getKey()).at(now).reason("delete").build(), n.getValue().getArrivedAt() + 1,
						n.getValue().getItems());
				}
			}
		}
	}

	/**
	 * What the account keeps of it, saved with its new history: which trades of the file aren't its own ({@link LeftOutTrades}), and what
	 * {@link #settle} has to do.
	 *
	 * @param all what it gave back before
	 */
	JsonArray entry(JsonArray all, Filepath aside, long now)
	{
		JsonObject g = new JsonObject();
		g.add("file", claim.get("file"));
		g.add("original", claim.get("original"));
		g.addProperty("at", now);
		g.addProperty(WAS, aside.getFileName());
		List<String> kept = new ArrayList<>();
		JsonObject under = new JsonObject();
		ids.forEach((id, trade) ->
		{
			if (!goes(trade) || under2.contains(id))
			{
				kept.add(id);
				if (!trade.equals(id))
				{
					under.addProperty(id, trade);
				}
			}
		});
		g.add(LeftOutTrades.KEPT, LeftOutTrades.json(kept));
		if (under.size() > 0)
		{
			g.add(LeftOutTrades.UNDER, under);
		}
		if (claim.has(COPY))
		{
			g.add(COPY, claim.get(COPY));
		}
		if (claim.has(Claims.OWN))
		{
			g.add(Claims.OWN, claim.get(Claims.OWN));
		}
		if (named != null)
		{
			g.addProperty(LeftOutTrades.NAMED, named);
		}
		g.addProperty(LeftOutTrades.OPEN, true);
		JsonArray out = new JsonArray();
		all.forEach(e ->
		{
			if (!e.getAsJsonObject().get("file").equals(g.get("file")))
			{
				out.add(e);
			}
		});
		out.add(g);
		return out;
	}

	// ------------------------------------------------------------------ the file

	/** Something is still to do with a file the account gave back. */
	static boolean isOpen(AccountState state)
	{
		for (JsonElement e : state.gaveBack())
		{
			if (e.getAsJsonObject().has(LeftOutTrades.OPEN))
			{
				return true;
			}
		}
		return false;
	}

	/** The account gave this file back: neither its name nor a login gives it to the account again. */
	static boolean has(AccountState state, String file)
	{
		for (JsonElement e : state.gaveBack())
		{
			if (file.equalsIgnoreCase(nameOf(e.getAsJsonObject())))
			{
				return true;
			}
		}
		return false;
	}

	/** The name a file given back has now. */
	static String nameOf(JsonObject gaveBack)
	{
		return gaveBack.get(gaveBack.has(LeftOutTrades.AS) ? LeftOutTrades.AS : "file").getAsString();
	}

	/** The history in a folder was made when a file was given back, and the one from before is this folder. */
	static boolean madeAfter(AccountState state, String aside)
	{
		for (JsonElement e : state.gaveBack())
		{
			if (aside.equals(e.getAsJsonObject().get(WAS).getAsString()))
			{
				return true;
			}
		}
		return false;
	}

	/**
	 * The file is there for another account as it was before the claim, under its own name when that is free. Every step can be done
	 * again: a stop between two of them, or a file another program holds, only leaves the rest for later. Ledger thread, in the client
	 * that writes the profile.
	 */
	static void settle(ProfileStore profile, AccountStore account) throws IOException
	{
		Filepath root = profile.gameRoot();
		for (JsonElement e : account.state().gaveBack())
		{
			JsonObject g = e.getAsJsonObject();
			if (!g.has(LeftOutTrades.OPEN))
			{
				continue;
			}
			String original = g.get("original").getAsString();
			if (g.has(COPY))
			{
				V1Archive.standNoMore(root, account.accountHash(), profile.options());
			}
			if (g.has(Claims.OWN))
			{
				keepOwn(profile, g);
			}
			String file = g.get("file").getAsString();
			String named = g.has(LeftOutTrades.NAMED) ? g.get(LeftOutTrades.NAMED).getAsString() : null;
			boolean move = named != null && !named.equals(file) && V1Archive.isOriginal(root, original, root.joinSegment(named));
			String as = g.has(LeftOutTrades.AS) ? g.get(LeftOutTrades.AS).getAsString() : file;
			boolean there = holds(root, as, file, original);
			if (there && move && new V1Source(as, root.joinSegment(as)).orders().keySet()
				.containsAll(V1Archive.originalSource(root, file, original).orders().keySet()))
			{
				root.joinSegment(named).delete(); // saved again under its name meanwhile, with all of this one, which is kept in .1x too
			}
			else if (move || !there)
			{
				if (root.joinSegment(as).exists())
				{
					// somebody else has the name by now
					as = V1Files.earlierName(profile, account.accountHash(), file);
				}
				g.addProperty(LeftOutTrades.AS, as); // known before it is there: done again, it isn't written twice
				account.saveState();
				if (move)
				{
					Dirs.move(root.joinSegment(named), root.joinSegment(as));
				}
				else
				{
					V1Archive.unpackOriginal(root, original, root.joinSegment(as), profile.options());
				}
			}
			g.addProperty(LeftOutTrades.AS, as);
			g.remove(LeftOutTrades.OPEN);
			g.remove(COPY);
			g.remove(LeftOutTrades.NAMED);
			g.remove(Claims.OWN);
			account.saveState();
		}
	}

	/** The claim's copy of the account's own file belongs to the claim: it goes into the folder that has that ({@link #WAS}). */
	private static void keepOwn(ProfileStore profile, JsonObject g) throws IOException
	{
		String name = g.get(Claims.OWN).getAsString();
		Filepath copy = V1Archive.ownCopy(profile.gameRoot(), name);
		Filepath folder = profile.accountsDir().joinSegment(g.get(WAS).getAsString());
		if (copy.exists() && folder.exists())
		{
			Dirs.move(copy, folder.joinSegment(name));
		}
		else
		{
			copy.deleteIfExists();
		}
	}

	/** The file under this name is what the account took over, or what a 1.x client made of it since. */
	private static boolean holds(Filepath root, String name, String file, String original) throws IOException
	{
		Filepath f = root.joinSegment(name);
		return V1Archive.isOriginal(root, original, f)
			|| f.exists() && V1BackupFile.share(V1Archive.originalSource(root, file, original), new V1Source(name, f));
	}
}
