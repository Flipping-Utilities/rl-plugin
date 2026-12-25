package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.unresolved.UnresolvedService.Options;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;

/**
 * "I kept these", "Bought on Alt" and "I know what it cost", answered while the order still sells, for what it sells later too. These
 * answers name lots or a cost, so each later part gets an answer of its own, with the question's own choice for its units; recipes and
 * decants need none, the engine makes the later parts like the first.
 * <ul>
 *   <li>Only an answer that was given while its order sold is followed ({@link #FOLLOWS}), and the newest one of the sale.</li>
 *   <li>The PC that writes the sale's account does it. The ids come from the first answer and the part, so two PCs that both do it write
 *   the same records, and the key is the first answer's: they are one row under "Resolved", and are undone with it.</li>
 *   <li>What the kept units, the other account's or the ledger don't allow is asked about when the order ends, as without this.</li>
 *   <li>An answer whose first one was taken back meanwhile, on another PC, is taken back too.</li>
 * </ul>
 * Threads: {@link #follow} on the detector thread; the rest on any.
 */
@Slf4j
final class FollowedAnswers
{
	/** Key of the journal line of an answer that is followed. */
	static final String FOLLOWS = "fl";
	private static final String MARK = "{\"" + FOLLOWS + "\":1}";
	/** The id of a later part's answer: the first one's, when the part sold, and a number when it takes several records. */
	private static final Pattern LATER = Pattern.compile("(.+)\\.f[0-9a-z]+(-[0-9]+)?");
	/** Another PC writes the account: how long its answer for a new part can take to come, before the player is asked here. */
	static final long OTHER_PC_MS = 10 * 60_000L;

	private final LedgerEngine engine;
	private final Options opt;
	private final AnswerService answers;
	/** The newest followed answer per sale ({@link Det#saleOfKey}), and the ids of the later parts' answers there are. */
	private volatile Map<String, DecisionRecord> first = Collections.emptyMap();
	private volatile Set<String> later = Collections.emptySet();
	/** Later answers that couldn't be written: asked about instead. */
	private final Set<String> failed = ConcurrentHashMap.newKeySet();
	private boolean running;

	FollowedAnswers(LedgerEngine engine, Options opt, AnswerService answers)
	{
		this.engine = engine;
		this.opt = opt;
		this.answers = answers;
	}

	/** Marks an answer given while its order sells, if it is one of those that are followed. */
	static List<LedgerRecord> marked(List<LedgerRecord> answer)
	{
		List<LedgerRecord> out = new ArrayList<>(answer);
		out.replaceAll(r -> r instanceof DecisionRecord && follows((DecisionRecord) r) ? ((DecisionRecord) r).toBuilder().extra(MARK).build() : r);
		return out;
	}

	private static boolean follows(DecisionRecord d)
	{
		return d.getType() == DecisionType.ANSWER && (d.getOp() == DecisionOp.TRANSFER || d.getOp() == DecisionOp.MOVE && d.getPool() == Pool.FLIP
			|| d.getOp() == DecisionOp.NONE && cost(d) != null);
	}

	private static boolean isMarked(DecisionRecord d)
	{
		return d.getExtra() != null && d.getExtra().contains("\"" + FOLLOWS + "\"") && follows(d);
	}

	/** Whether one of these answers holds for what the sale's order sells later. */
	static boolean holdsFor(List<DecisionRecord> answers, int item, String trade)
	{
		String sale = item + ":" + trade;
		return answers.stream().anyMatch(d -> d.getKey() != null && isMarked(d) && sale.equals(Det.saleOfKey(d.getKey())));
	}

	/** The id of the cost that "I know what it cost" entered. */
	private static String cost(DecisionRecord d)
	{
		return d.getRefs().stream().filter(Refs::isMovement).map(Refs::id).findFirst().orElse(null);
	}

	/** The first answer's id, of the id of a later part's; null for any other. */
	static String firstOf(String id)
	{
		Matcher m = LATER.matcher(id);
		return m.matches() ? m.group(1) : null;
	}

	private static String laterId(DecisionRecord of, Suggestion s)
	{
		return of.getId() + ".f" + Long.toString(s.getAtMs(), 36);
	}

	/** Takes over the answers of a snapshot ({@link SuggestionStore#publish}). */
	void note(List<DecisionRecord> all)
	{
		Map<String, DecisionRecord> newest = new HashMap<>();
		Set<String> ids = new HashSet<>();
		for (DecisionRecord d : all)
		{
			String sale = d.getKey() == null || d.getType() != DecisionType.ANSWER ? null : Det.saleOfKey(d.getKey());
			if (sale != null && firstOf(d.getId()) != null)
			{
				ids.add(d.getId());
			}
			else if (sale != null && isMarked(d))
			{
				newest.merge(sale, d, FollowedAnswers::newest);
			}
		}
		first = newest;
		later = ids;
	}

	/** (An answer can take several records of one moment: by id then, the same on every PC.) */
	private static DecisionRecord newest(DecisionRecord a, DecisionRecord b)
	{
		int c = Long.compare(changedAt(a), changedAt(b));
		return (c != 0 ? c : a.getId().compareTo(b.getId())) > 0 ? a : b;
	}

	private static long changedAt(DecisionRecord d)
	{
		return d.getModifiedAt() != null ? d.getModifiedAt() : d.getMadeAt();
	}

	/** Whether a question is about to get the sale's answer, here or from the PC that writes the account: it isn't asked meanwhile. */
	boolean expects(Suggestion s)
	{
		DecisionRecord of = of(s);
		return of != null && (engine.writes(s.getAccount()) ? open(of, s) : opt.getClock().getAsLong() - s.getAtMs() < OTHER_PC_MS);
	}

	/** The answer a question's units follow, when the question can be answered like that. */
	private DecisionRecord of(Suggestion s)
	{
		Map<String, DecisionRecord> all = first;
		String sale = all.isEmpty() || s.getUncovered() <= 0 ? null : Det.saleOfKey(s.getKey());
		DecisionRecord of = sale == null ? null : all.get(sale);
		return of == null || choice(of, s) == null ? null : of;
	}

	/** Not when the part has its answer already (there was enough for some of it), or was refused one. */
	private boolean open(DecisionRecord of, Suggestion s)
	{
		String id = laterId(of, s);
		return !later.contains(id) && !failed.contains(id);
	}

	/** The question's choice that says the same. */
	private static Choice choice(DecisionRecord of, Suggestion s)
	{
		for (Choice c : s.getChoices())
		{
			if (of.getOp() == DecisionOp.MOVE ? AnswerId.KEPT.equals(c.getId()) : of.getOp() == DecisionOp.NONE ? AnswerId.COST.equals(c.getId())
				: !c.getRecords().isEmpty() && c.getRecords().stream().allMatch(r -> r instanceof DecisionRecord
					&& ((DecisionRecord) r).getOp() == DecisionOp.TRANSFER && of.getAccount().equals(((DecisionRecord) r).getAccount())))
			{
				return c;
			}
		}
		return null;
	}

	/**
	 * Answers the later parts that wait for it, and takes back what is left of answers that were undone elsewhere. Detector thread.
	 *
	 * @return whether one couldn't be answered, and is asked about after all
	 */
	boolean follow(List<Suggestion> open)
	{
		if (running)
		{
			return false; // (what is written here comes back as a pass, on this thread in an inline service)
		}
		running = true;
		try
		{
			boolean refused = false;
			takeBack();
			for (Suggestion s : open)
			{
				DecisionRecord of = of(s);
				if (of != null && engine.writes(s.getAccount()) && open(of, s) && !answer(of, s))
				{
					failed.add(laterId(of, s));
					refused = true;
				}
			}
			return refused;
		}
		finally
		{
			running = false;
		}
	}

	private boolean answer(DecisionRecord of, Suggestion s)
	{
		try
		{
			String each = null;
			if (of.getOp() == DecisionOp.NONE)
			{
				MovementRecord m = answers.movement(of.getAccount(), s.getItemId(), cost(of));
				if (m == null || m.isDeleted() || m.getValue() == null || m.getQty() <= 0)
				{
					return false;
				}
				each = Long.toString(m.getValue() / m.getQty());
			}
			answers.answerLater(of, s, choice(of, s).getId(), each, laterId(of, s));
			return true;
		}
		catch (RuntimeException e)
		{
			log.debug("the rest of {} isn't answered like the first of it: {}", s.getKey(), e.getMessage());
			return false;
		}
	}

	private void takeBack()
	{
		Set<String> firsts = new HashSet<>();
		later.forEach(id -> firsts.add(firstOf(id)));
		if (firsts.isEmpty())
		{
			return;
		}
		try
		{
			Set<String> undone = engine.undone(firsts).join();
			if (!undone.isEmpty())
			{
				answers.undoLater(undone);
			}
		}
		catch (RuntimeException e)
		{
			log.warn("answers for later parts couldn't be taken back", e);
		}
	}
}
