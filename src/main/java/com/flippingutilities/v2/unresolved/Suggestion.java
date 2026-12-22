package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import lombok.Value;

/**
 * A detector's finding with everything the Unresolved views need: the stable record (records.md §12), what we saw in
 * plain words, our best guess and the other answers. Immutable; rebuilt on every detector run.
 * <p>
 * Two forms share this class:
 * <ul>
 *   <li><b>Full</b> (what the detectors build, {@link #builder}): the record with its guess decision, the texts and
 *   every choice with the records an answer writes.</li>
 *   <li><b>Lean</b> ({@link #lean}): a pre-2.0 backlog row, kept in the view only to be listed, counted, grouped and
 *   bulk-answered (a large history has thousands: W3 measured ~1.5 KB each in the full form). It keeps the numbers,
 *   the short guess text and the choice ids with their profit changes; the record is rebuilt from the key, and the
 *   detail texts ({@link #getSaleLine}, {@link #getWhatWeSaw}: they throw), labels, effects and rules are null. The detail page,
 *   a preview or an answer rescans the item for the full form ({@link ScanCoordinator#full}).</li>
 * </ul>
 */
public final class Suggestion
{
	/** "No value" for the lean form's long fields (a null Long in the full form). */
	static final long NONE = Long.MIN_VALUE;

	private static final byte LIVE = 1, UNCHECKED = 2, CHECK_ID = 4;

	// ------------------------------------------------------------------ both forms
	private final String key;
	private final String detector;
	private final String account;
	private final int itemId;
	private final UnresolvedKind kind;
	private final String itemName;
	private final String guessText;
	private final String guessResult;
	private final String group;
	private final String guessChoice;
	private final long qty;
	private final long uncovered;
	private final long atMs;
	private final long stake;
	/** The record's confidence (before {@link #getConfidence}'s "no guess, no confidence"). */
	private final Confidence confidence;
	private final byte flags;

	// ------------------------------------------------------------------ full form (null when lean)
	private final Full full;

	// ------------------------------------------------------------------ lean form
	private final long valueNow;
	/** The detector's estimate of the guess (a check's cache id uses it; the shown guess may carry the check's). */
	private final long estimate;
	private final ChoiceSpec spec;
	/** Profit change of each choice of {@link #spec} ({@link #NONE}: unknown); a shared array when all are unknown. */
	private final long[] deltas;
	/** Claims: own oldest units as {@code long[]{item, units, item, units...}}, or a {@code Claim[]}; null for none. */
	private final Object claims;

	/** What only the full form carries. */
	private static final class Full
	{
		final SuggestionRecord record;
		final Long valueNow;
		final String saleLine;
		final String whatWeSaw;
		final List<Choice> choices;
		final String checkId;
		final List<Claim> claims;

		Full(SuggestionRecord record, Long valueNow, String saleLine, String whatWeSaw, List<Choice> choices, String checkId,
			List<Claim> claims)
		{
			this.record = record;
			this.valueNow = valueNow;
			this.saleLine = saleLine;
			this.whatWeSaw = whatWeSaw;
			this.choices = choices;
			this.checkId = checkId;
			this.claims = claims;
		}
	}

	private Suggestion(SuggestionBuilder b)
	{
		SuggestionRecord r = b.record;
		this.key = r == null ? null : r.getKey();
		this.detector = r == null ? null : r.getDetector();
		this.account = r == null ? null : r.getAccount();
		this.itemId = r == null ? 0 : r.getItemId();
		this.confidence = r == null ? null : r.getConfidence();
		this.kind = b.kind;
		this.itemName = b.itemName;
		this.guessText = b.guessText;
		this.guessResult = b.guessResult;
		this.group = b.group;
		this.guessChoice = b.guessChoice;
		this.qty = b.qty;
		this.uncovered = b.uncovered;
		this.atMs = b.atMs;
		this.stake = b.stake;
		this.flags = (byte) ((r != null && r.getOrigin() != Origin.MIGRATION ? LIVE : 0) | (b.unchecked ? UNCHECKED : 0));
		this.full = new Full(r, b.valueNow, b.saleLine, b.whatWeSaw, Collections.unmodifiableList(new ArrayList<>(b.choices)),
			b.checkId, b.claims == null ? Collections.emptyList() : b.claims);
		this.valueNow = NONE;
		this.estimate = NONE;
		this.spec = null;
		this.deltas = null;
		this.claims = null;
	}

	private Suggestion(String key, String detector, String account, int itemId, UnresolvedKind kind, String itemName,
		String guessText, String guessResult, String group, String guessChoice, long qty, long uncovered, long atMs, long stake,
		Confidence confidence, byte flags, long valueNow, long estimate, ChoiceSpec spec, long[] deltas, Object claims)
	{
		this.key = key;
		this.detector = detector;
		this.account = account;
		this.itemId = itemId;
		this.kind = kind;
		this.itemName = itemName;
		this.guessText = guessText;
		this.guessResult = guessResult;
		this.group = group;
		this.guessChoice = guessChoice;
		this.qty = qty;
		this.uncovered = uncovered;
		this.atMs = atMs;
		this.stake = stake;
		this.confidence = confidence;
		this.flags = flags;
		this.full = null;
		this.valueNow = valueNow;
		this.estimate = estimate;
		this.spec = spec;
		this.deltas = deltas;
		this.claims = claims;
	}

	// ================================================================== the lean form

	/** Shares repeated strings (item names, guess texts, groups) between the lean rows of one service. */
	static final class Interner
	{
		private final java.util.Map<String, String> strings = new java.util.HashMap<>();

		synchronized String of(String s)
		{
			if (s == null)
			{
				return null;
			}
			String k = strings.putIfAbsent(s, s);
			return k == null ? s : k;
		}

		synchronized void clear()
		{
			strings.clear();
		}
	}

	/**
	 * The lean form of a full suggestion: what the backlog list, its counts, totals, groups, bulk answers and badges
	 * read. Choices keep their id, input kind and profit change, and whether they had records (an answer then rescans
	 * the item, as {@link Choice#isDeferred} did).
	 */
	static Suggestion lean(Suggestion s, Interner in)
	{
		if (s.full == null)
		{
			return s;
		}
		List<Choice> cs = s.full.choices;
		String[] ids = new String[cs.size()];
		Choice.Input[] inputs = new Choice.Input[cs.size()];
		boolean[] deferred = new boolean[cs.size()];
		long[] deltas = new long[cs.size()];
		boolean anyDelta = false;
		for (int i = 0; i < cs.size(); i++)
		{
			Choice c = cs.get(i);
			ids[i] = c.getId();
			inputs[i] = c.getInput();
			deferred[i] = c.isDeferred() || !c.getRecords().isEmpty();
			deltas[i] = c.getProfitDelta() == null ? NONE : c.getProfitDelta();
			anyDelta |= c.getProfitDelta() != null;
		}
		ChoiceSpec spec = ChoiceSpec.of(ids, inputs, deferred);
		// the detector's output, before any check is applied (publish applies them to the lean row)
		Choice g = s.guess();
		long est = g == null || g.getProfitDelta() == null ? NONE : g.getProfitDelta();
		return new Suggestion(s.key, Det.canonical(s.detector), in.of(s.account), s.itemId, s.kind, in.of(s.itemName),
			in.of(s.guessText), in.of(s.guessResult), in.of(s.group), spec.canonicalId(s.guessChoice), s.qty, s.uncovered, s.atMs,
			s.stake, s.confidence, s.flags,
			s.full.valueNow == null ? NONE : s.full.valueNow, est, spec, anyDelta ? deltas : spec.noDeltas,
			packClaims(s.account, s.full.claims, in));
	}

	/** A lean row read back from the persisted pass cache. */
	static Suggestion lean(String key, String detector, String account, int itemId, String itemName, String guessText,
		String guessResult, String group, String guessChoice, long qty, long uncovered, long atMs, long stake, Confidence confidence,
		boolean live, long valueNow, long estimate, ChoiceSpec spec, long[] deltas, List<Claim> claims, Interner in)
	{
		boolean anyDelta = false;
		for (long d : deltas)
		{
			anyDelta |= d != NONE;
		}
		return new Suggestion(key, Det.canonical(detector), in.of(account), itemId, Det.kind(detector), in.of(itemName),
			in.of(guessText), in.of(guessResult), in.of(group), spec.canonicalId(guessChoice), qty, uncovered, atMs, stake, confidence,
			live ? LIVE : 0, valueNow, estimate, spec, anyDelta ? deltas : spec.noDeltas, packClaims(account, claims, in));
	}

	private static Object packClaims(String account, List<Claim> claims, Interner in)
	{
		if (claims == null || claims.isEmpty())
		{
			return null;
		}
		boolean own = true;
		for (Claim c : claims)
		{
			own &= c.getRef() == null && account.equals(c.getAccount());
		}
		if (own)
		{
			long[] out = new long[claims.size() * 2];
			for (int i = 0; i < claims.size(); i++)
			{
				out[2 * i] = claims.get(i).getItemId();
				out[2 * i + 1] = claims.get(i).getUnits();
			}
			return out;
		}
		Claim[] out = new Claim[claims.size()];
		for (int i = 0; i < claims.size(); i++)
		{
			Claim c = claims.get(i);
			out[i] = new Claim(in.of(c.getAccount()), c.getItemId(), c.getUnits(), c.getRef());
		}
		return out;
	}

	/** True for the lean form (no texts, no records: {@link ScanCoordinator#full} rebuilds the full one). */
	public boolean isLean()
	{
		return full == null;
	}

	/** The detector's estimate of the guess's profit change (before any engine check), or null. */
	Long estimate()
	{
		if (full != null)
		{
			Choice g = guess();
			return g == null ? null : g.getProfitDelta();
		}
		return estimate == NONE ? null : estimate;
	}

	/** The record's confidence, whether or not there is a guess. */
	Confidence recordConfidence()
	{
		return confidence;
	}

	/**
	 * This lean row as the view shows it after its engine check: {@code conf}, whether it waits for a check, the guess's
	 * shown profit change ({@code shown}, null: keep the estimate) and whether it carries its check id.
	 */
	Suggestion withCheckState(Confidence conf, boolean unchecked, Long shown, boolean checkId)
	{
		long[] d = deltas;
		int gi = guessChoice == null ? -1 : spec.indexOf(guessChoice);
		if (shown != null && gi >= 0 && d[gi] != shown)
		{
			d = d.clone();
			d[gi] = shown;
		}
		byte f = (byte) ((flags & LIVE) | (unchecked ? UNCHECKED : 0) | (checkId ? CHECK_ID : 0));
		return new Suggestion(key, detector, account, itemId, kind, itemName, guessText, guessResult, group, guessChoice, qty,
			uncovered, atMs, stake, conf, f, valueNow, estimate, spec, d, claims);
	}

	/** The choice layout of lean rows, shared between rows with the same answers. */
	static final class ChoiceSpec
	{
		private static final ConcurrentHashMap<String, ChoiceSpec> SPECS = new ConcurrentHashMap<>();

		final String[] ids;
		final Choice.Input[] inputs;
		final boolean[] deferred;
		final long[] noDeltas;

		private ChoiceSpec(String[] ids, Choice.Input[] inputs, boolean[] deferred)
		{
			this.ids = ids;
			this.inputs = inputs;
			this.deferred = deferred;
			this.noDeltas = new long[ids.length];
			Arrays.fill(noDeltas, NONE);
		}

		static ChoiceSpec of(String[] ids, Choice.Input[] inputs, boolean[] deferred)
		{
			StringBuilder k = new StringBuilder();
			for (int i = 0; i < ids.length; i++)
			{
				k.append(ids[i]).append('/').append(inputs[i].ordinal()).append(deferred[i] ? '+' : '-').append('|');
			}
			return SPECS.computeIfAbsent(k.toString(), x -> {
				String[] in = new String[ids.length];
				for (int i = 0; i < ids.length; i++)
				{
					in[i] = ids[i].intern();
				}
				return new ChoiceSpec(in, inputs.clone(), deferred.clone());
			});
		}

		int indexOf(String id)
		{
			for (int i = 0; i < ids.length; i++)
			{
				if (ids[i].equals(id))
				{
					return i;
				}
			}
			return -1;
		}

		String canonicalId(String id)
		{
			int i = id == null ? -1 : indexOf(id);
			return i < 0 ? id : ids[i];
		}
	}

	// ================================================================== reading

	public SuggestionRecord getRecord()
	{
		if (full != null)
		{
			return full.record;
		}
		return SuggestionRecord.builder().key(key).detector(detector).itemId(itemId).account(account).anchors(getAnchors())
			.gp(estimate()).confidence(confidence).origin(isLive() ? Origin.LIVE : Origin.MIGRATION).createdAt(atMs).build();
	}

	/** The trade (or movement) ids the suggestion is about. */
	public List<String> getAnchors()
	{
		if (full != null)
		{
			return full.record.getAnchors();
		}
		int a = key.indexOf(':');
		int b = a < 0 ? -1 : key.indexOf(':', a + 1);
		return b < 0 ? Collections.emptyList() : Arrays.asList(key.substring(b + 1).split("\\+"));
	}

	public UnresolvedKind getKind()
	{
		return kind;
	}

	public String getItemName()
	{
		return itemName;
	}

	/** Units the suggestion is about (sold units with a missing buy, held units...). */
	public long getQty()
	{
		return qty;
	}

	/** Units of {@link #getQty} with no buy at all before an answer (a missing buy); 0 when the sale is paired already. */
	public long getUncovered()
	{
		return uncovered;
	}

	/** When the anchor happened (the sale, or the oldest held buy): ages and "new" use it. */
	public long getAtMs()
	{
		return atMs;
	}

	/** gp at stake: the sale value not counted in profit, or the cost of the held units. */
	public long getStake()
	{
		return stake;
	}

	/** Units valued at today's price (backlog totals), or null without a price. */
	public Long getValueNow()
	{
		return full != null ? full.valueNow : valueNow == NONE ? null : valueNow;
	}

	/**
	 * Under the name on the detail page: "sold 1 · 1.48B · Mon 14 Dec". Full form only: a lean row has no texts, so asking
	 * it is a bug (rescan it with {@link ScanCoordinator#full} or {@link UnresolvedService#checked} first).
	 */
	public String getSaleLine()
	{
		return requireFull("getSaleLine").saleLine;
	}

	/** Short guess for the list row: "from {Kept}", "blowpipe + scales", "rebought 9h later". */
	public String getGuessText()
	{
		return guessText;
	}

	/** Row result when it is a word rather than gp ("reverse", "Investments"). */
	public String getGuessResult()
	{
		return guessResult;
	}

	/** Plain words, may use {Kept} markers. Full form only, as {@link #getSaleLine}. */
	public String getWhatWeSaw()
	{
		return requireFull("getWhatWeSaw").whatWeSaw;
	}

	private Full requireFull(String what)
	{
		if (full == null)
		{
			throw new IllegalStateException(what + " on a lean backlog row (" + key + "): it has no texts; get its full form "
				+ "with UnresolvedService.checked or full first");
		}
		return full;
	}

	private String saleLineOrNull()
	{
		return full == null ? null : full.saleLine;
	}

	private String whatWeSawOrNull()
	{
		return full == null ? null : full.whatWeSaw;
	}

	/** Display group for bulk answers: the recipe name, "Torva platebody", ... */
	public String getGroup()
	{
		return group;
	}

	/** Id of the recommended choice (the guess), or null when there is none. */
	public String getGuessChoice()
	{
		return guessChoice;
	}

	/**
	 * The answers. In the lean form they carry their id, input kind, profit change and items only (no label, effect,
	 * rule or records); one that had records is {@link Choice#isDeferred}.
	 */
	public List<Choice> getChoices()
	{
		if (full != null)
		{
			return full.choices;
		}
		List<Choice> out = new ArrayList<>(spec.ids.length);
		for (int i = 0; i < spec.ids.length; i++)
		{
			out.add(leanChoice(i));
		}
		return out;
	}

	private Choice leanChoice(int i)
	{
		return Choice.builder().id(spec.ids[i]).input(spec.inputs[i]).profitDelta(deltas[i] == NONE ? null : deltas[i])
			.account(account).items(spec.deferred[i] ? null : new int[]{itemId}).deferred(spec.deferred[i]).build();
	}

	/**
	 * A recipe or decant guess the detector rates sure that the engine hasn't checked yet (pre-2.0 backlog guesses are
	 * checked lazily, see {@link UnresolvedService#requestChecks}). Its confidence stays likely until the check says sure.
	 */
	public boolean isUnchecked()
	{
		return (flags & UNCHECKED) != 0;
	}

	/**
	 * Id of the engine check this guess carries (key, estimate and unpaired units: a sale can get two suggestions under
	 * one key), set when the view is published; null for guesses that aren't engine-checked.
	 */
	public String getCheckId()
	{
		if (full != null)
		{
			return full.checkId;
		}
		return (flags & CHECK_ID) == 0 ? null : key + "#" + (estimate == NONE ? "null" : String.valueOf(estimate)) + "#" + uncovered;
	}

	/** Lot units a guess would consume, so later detectors don't flag them. */
	public List<Claim> getClaims()
	{
		if (full != null)
		{
			return full.claims;
		}
		if (claims == null)
		{
			return Collections.emptyList();
		}
		if (claims instanceof Claim[])
		{
			return Arrays.asList((Claim[]) claims);
		}
		long[] c = (long[]) claims;
		List<Claim> out = new ArrayList<>(c.length / 2);
		for (int i = 0; i < c.length; i += 2)
		{
			out.add(new Claim(account, (int) c[i], c[i + 1], null));
		}
		return out;
	}

	public String getKey()
	{
		return key;
	}

	public String getDetector()
	{
		return detector;
	}

	public String getAccount()
	{
		return account;
	}

	public int getItemId()
	{
		return itemId;
	}

	public Confidence getConfidence()
	{
		return guessChoice == null ? null : confidence;
	}

	public boolean isLive()
	{
		return (flags & LIVE) != 0;
	}

	public Choice choice(String id)
	{
		if (full == null)
		{
			int i = id == null ? -1 : spec.indexOf(id);
			return i < 0 ? null : leanChoice(i);
		}
		for (Choice c : full.choices)
		{
			if (c.getId().equals(id))
			{
				return c;
			}
		}
		return null;
	}

	public Choice guess()
	{
		return guessChoice == null ? null : choice(guessChoice);
	}

	/** The guess's profit change (the engine-checked one once checked), or null; no allocation in the lean form. */
	public Long guessDelta()
	{
		if (guessChoice == null)
		{
			return null;
		}
		if (full != null)
		{
			Choice g = guess();
			return g == null ? null : g.getProfitDelta();
		}
		int i = spec.indexOf(guessChoice);
		return i < 0 || deltas[i] == NONE ? null : deltas[i];
	}

	/** True when this has a choice with that id (no allocation in the lean form). */
	public boolean hasChoice(String id)
	{
		return full == null ? id != null && spec.indexOf(id) >= 0 : choice(id) != null;
	}

	/** True when there is a guess (its choice exists). */
	public boolean hasGuess()
	{
		return guessChoice != null && hasChoice(guessChoice);
	}

	/** Number of choices; with {@link #choiceId}, {@link #choiceInput} and {@link #choiceDelta}, reads them without allocating. */
	public int choiceCount()
	{
		return full == null ? spec.ids.length : full.choices.size();
	}

	public String choiceId(int i)
	{
		return full == null ? spec.ids[i] : full.choices.get(i).getId();
	}

	public Choice.Input choiceInput(int i)
	{
		return full == null ? spec.inputs[i] : full.choices.get(i).getInput();
	}

	public Long choiceDelta(int i)
	{
		return full == null ? (deltas[i] == NONE ? null : deltas[i]) : full.choices.get(i).getProfitDelta();
	}

	/** Lean-form internals for the pass cache ({@link PassCache}). */
	ChoiceSpec spec()
	{
		return spec;
	}

	long[] deltas()
	{
		return deltas;
	}

	long rawValueNow()
	{
		return valueNow;
	}

	long rawEstimate()
	{
		return estimate;
	}

	/** A builder of the full form with this suggestion's fields (a lean one gets its lean choices and rebuilt record). */
	public SuggestionBuilder toBuilder()
	{
		SuggestionBuilder b = new SuggestionBuilder().record(getRecord()).kind(kind).itemName(itemName).qty(qty).uncovered(uncovered)
			.atMs(atMs).stake(stake).valueNow(getValueNow()).saleLine(saleLineOrNull()).guessText(guessText).guessResult(guessResult)
			.whatWeSaw(whatWeSawOrNull()).group(group).guessChoice(guessChoice).choices(getChoices()).unchecked(isUnchecked())
			.checkId(getCheckId()).claims(getClaims());
		return b;
	}

	public static SuggestionBuilder builder()
	{
		return new SuggestionBuilder();
	}

	@Override
	public boolean equals(Object o)
	{
		if (this == o)
		{
			return true;
		}
		if (!(o instanceof Suggestion))
		{
			return false;
		}
		Suggestion s = (Suggestion) o;
		return Objects.equals(getRecord(), s.getRecord()) && kind == s.kind && Objects.equals(itemName, s.itemName) && qty == s.qty
			&& uncovered == s.uncovered && atMs == s.atMs && stake == s.stake && Objects.equals(getValueNow(), s.getValueNow())
			&& Objects.equals(saleLineOrNull(), s.saleLineOrNull()) && Objects.equals(guessText, s.guessText)
			&& Objects.equals(guessResult, s.guessResult) && Objects.equals(whatWeSawOrNull(), s.whatWeSawOrNull())
			&& Objects.equals(group, s.group) && Objects.equals(guessChoice, s.guessChoice) && Objects.equals(getChoices(), s.getChoices())
			&& isUnchecked() == s.isUnchecked() && Objects.equals(getCheckId(), s.getCheckId()) && Objects.equals(getClaims(), s.getClaims());
	}

	@Override
	public int hashCode()
	{
		return Objects.hash(key, kind, qty, atMs, stake, guessChoice);
	}

	@Override
	public String toString()
	{
		return "Suggestion(" + key + ", " + kind + ", qty " + qty + ", stake " + stake + ", guess " + guessChoice + " " + guessText
			+ ", " + confidence + (isLean() ? ", lean" : "") + (isUnchecked() ? ", unchecked" : "") + ")";
	}

	/** Builds the full form. */
	public static final class SuggestionBuilder
	{
		private SuggestionRecord record;
		private UnresolvedKind kind;
		private String itemName;
		private long qty;
		private long uncovered;
		private long atMs;
		private long stake;
		private Long valueNow;
		private String saleLine;
		private String guessText;
		private String guessResult;
		private String whatWeSaw;
		private String group;
		private String guessChoice;
		private final List<Choice> choices = new ArrayList<>();
		private boolean unchecked;
		private String checkId;
		private List<Claim> claims;

		public SuggestionBuilder record(SuggestionRecord v)
		{
			record = v;
			return this;
		}

		public SuggestionBuilder kind(UnresolvedKind v)
		{
			kind = v;
			return this;
		}

		public SuggestionBuilder itemName(String v)
		{
			itemName = v;
			return this;
		}

		public SuggestionBuilder qty(long v)
		{
			qty = v;
			return this;
		}

		public SuggestionBuilder uncovered(long v)
		{
			uncovered = v;
			return this;
		}

		public SuggestionBuilder atMs(long v)
		{
			atMs = v;
			return this;
		}

		public SuggestionBuilder stake(long v)
		{
			stake = v;
			return this;
		}

		public SuggestionBuilder valueNow(Long v)
		{
			valueNow = v;
			return this;
		}

		public SuggestionBuilder saleLine(String v)
		{
			saleLine = v;
			return this;
		}

		public SuggestionBuilder guessText(String v)
		{
			guessText = v;
			return this;
		}

		public SuggestionBuilder guessResult(String v)
		{
			guessResult = v;
			return this;
		}

		public SuggestionBuilder whatWeSaw(String v)
		{
			whatWeSaw = v;
			return this;
		}

		public SuggestionBuilder group(String v)
		{
			group = v;
			return this;
		}

		public SuggestionBuilder guessChoice(String v)
		{
			guessChoice = v;
			return this;
		}

		public SuggestionBuilder choice(Choice c)
		{
			choices.add(c);
			return this;
		}

		public SuggestionBuilder choices(java.util.Collection<? extends Choice> cs)
		{
			choices.addAll(cs);
			return this;
		}

		public SuggestionBuilder clearChoices()
		{
			choices.clear();
			return this;
		}

		public SuggestionBuilder unchecked(boolean v)
		{
			unchecked = v;
			return this;
		}

		public SuggestionBuilder checkId(String v)
		{
			checkId = v;
			return this;
		}

		public SuggestionBuilder claims(List<Claim> v)
		{
			claims = v;
			return this;
		}

		public Suggestion build()
		{
			return new Suggestion(this);
		}
	}

	/** Units of an item a guess would use up on an account (recipe inputs, transferred lots). */
	@Value
	public static class Claim
	{
		String account;
		int itemId;
		long units;
		/** A specific lot (ref), or null for "the oldest units of the item". */
		String ref;
	}
}
