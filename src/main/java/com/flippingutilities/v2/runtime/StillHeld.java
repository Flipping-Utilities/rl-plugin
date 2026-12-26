package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.Shares;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.AccountStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What an account had left at its upgrade, where the past isn't recalculated: the items the player ticked in the upgrade's window. The
 * upgrade notes them ({@link Edits#isStillHeld}): that they are open would only show in what isn't closed. Whoever closes the old
 * stock leaves these units open: a rebuild, a second PC whose player ticked nothing, and "Bring it back".
 */
final class StillHeld
{
	private StillHeld()
	{
	}

	/** The notes among these that count: each as it was changed last, and not taken back. */
	static Collection<DecisionRecord> notes(Collection<? extends LedgerRecord> choices)
	{
		Map<String, DecisionRecord> last = last(choices);
		last.values().removeIf(d -> !d.isActive());
		return last.values();
	}

	private static Map<String, DecisionRecord> last(Collection<? extends LedgerRecord> choices)
	{
		Map<String, DecisionRecord> out = new LinkedHashMap<>();
		for (LedgerRecord r : choices)
		{
			if (Edits.isStillHeld(r))
			{
				out.merge(((DecisionRecord) r).getId(), (DecisionRecord) r, (a, b) -> Edits.changedAt(b) >= Edits.changedAt(a) ? b : a);
			}
		}
		return out;
	}

	/** The units the player said to have still and doesn't have any more, by what was said last. By ref. */
	static Map<String, List<long[]>> takenBack(Collection<? extends LedgerRecord> choices)
	{
		Map<String, DecisionRecord> last = last(choices);
		Map<String, List<long[]>> held = units(notes(choices)), out = new HashMap<>();
		last.values().removeIf(DecisionRecord::isActive);
		units(last.values()).forEach((ref, of) ->
		{
			List<long[]> left = without(of, held.getOrDefault(ref, Collections.emptyList()));
			if (!left.isEmpty())
			{
				out.put(ref, left);
			}
		});
		return out;
	}

	/** The units, by the ref of the purchase they are of. */
	static Map<String, List<long[]>> units(Collection<DecisionRecord> notes)
	{
		Map<String, List<long[]>> out = new HashMap<>();
		notes.forEach(d -> out.computeIfAbsent(d.getRefs().get(0), k -> new ArrayList<>()).add(new long[]{d.getFrom(), d.getTo()}));
		return out;
	}

	/** By item, for an upgrade that is made again. */
	static Map<Integer, MigrationBuild.CarryIn> of(Collection<DecisionRecord> notes)
	{
		Map<Integer, MigrationBuild.CarryIn> out = new HashMap<>();
		byItem(notes).forEach((item, of) ->
		{
			Map<String, List<long[]>> units = noted(of);
			out.put(item, new MigrationBuild.CarryIn(units.values().stream().flatMap(List::stream).mapToLong(u -> u[1] - u[0]).sum(),
				of.get(0).getPool(), units, units, 0));
		});
		return out;
	}

	private static Map<Integer, List<DecisionRecord>> byItem(Collection<DecisionRecord> notes)
	{
		Map<Integer, List<DecisionRecord>> out = new HashMap<>();
		notes.forEach(d -> out.computeIfAbsent(d.getItemId(), k -> new ArrayList<>()).add(d));
		return out;
	}

	private static Map<String, List<long[]>> noted(Collection<DecisionRecord> notes)
	{
		Map<String, List<long[]>> out = new HashMap<>();
		notes.forEach(d -> out.computeIfAbsent(Refs.id(d.getRefs().get(0)), k -> new ArrayList<>())
			.add(new long[]{d.getFrom(), d.getTo(), d.getMadeAt(), d.getModifiedAt() == null ? 0 : d.getModifiedAt()}));
		return out;
	}

	/**
	 * The player answers again. An item without an answer stays as it was noted: another PC can have said so, whose 1.x file has items this
	 * one's lacks, or since the window was drawn here. What isn't ticked any more ({@link MigrationBuild.CarryIn#NONE}) is closed again, but
	 * for the units that something used since: those stay noted. What is ticked now is there from now on.
	 *
	 * @param choices the account's choices; the notes among them become what they are after this answer
	 * @param ticked  what the player changed, by item
	 * @param used    the noted units that results use ({@link #used})
	 * @return what the upgrade that is made again carries in
	 */
	static Map<Integer, MigrationBuild.CarryIn> answered(List<StoredRecord> choices, Map<Integer, MigrationBuild.CarryIn> ticked,
		Map<String, List<long[]>> used, long now)
	{
		Map<String, StoredRecord> lines = new LinkedHashMap<>();
		Map<String, DecisionRecord> last = last(records(choices));
		choices.stream().filter(s -> Edits.isStillHeld(s.getRecord())).forEach(s -> lines.put(((DecisionRecord) s.getRecord()).getId(), s));
		choices.removeIf(s -> Edits.isStillHeld(s.getRecord()));
		List<DecisionRecord> notes = new ArrayList<>();
		last.forEach((id, d) ->
		{
			List<DecisionRecord> after = d.isActive() ? answered(d, ticked.get(d.getItemId()), used, Math.max(now, Edits.changedAt(d) + 1))
				: Collections.singletonList(d);
			after.forEach(r -> choices.add(StoredRecord.of(lines.get(id).getArrivedAt(), lines.get(id).getItems(), r)));
			after.stream().filter(DecisionRecord::isActive).forEach(notes::add);
		});
		Map<Integer, List<DecisionRecord>> noted = byItem(notes);
		Map<Integer, MigrationBuild.CarryIn> out = of(notes);
		ticked.forEach((item, in) ->
		{
			if (in.qty > 0)
			{
				out.put(item, new MigrationBuild.CarryIn(in.qty, in.pool, null, noted(noted.getOrDefault(item, Collections.emptyList())), now));
			}
		});
		return out;
	}

	private static List<DecisionRecord> answered(DecisionRecord d, MigrationBuild.CarryIn ticked, Map<String, List<long[]>> used, long at)
	{
		if (ticked == null || ticked.qty > 0)
		{
			return Collections.singletonList(ticked == null || ticked.pool == d.getPool() ? d : d.toBuilder().pool(ticked.pool).modifiedAt(at).build());
		}
		List<long[]> all = Collections.singletonList(new long[]{d.getFrom(), d.getTo()});
		List<long[]> free = without(all, used.getOrDefault(d.getRefs().get(0), Collections.emptyList())), left = without(all, free);
		if (free.isEmpty())
		{
			return Collections.singletonList(d);
		}
		List<DecisionRecord> out = new ArrayList<>();
		if (left.isEmpty() || left.get(0)[0] != d.getFrom())
		{
			out.add(d.toBuilder().revertedAt(at).modifiedAt(at).build());
		}
		else
		{
			// (this note only gets shorter: what isn't there any more is said by notes of its own, so that every PC knows what to close)
			free.forEach(u -> out.add(d.toBuilder().id(MigrationBuild.heldId(d.getAccount(), Refs.id(d.getRefs().get(0)), u[0])).from(u[0]).to(u[1])
				.revertedAt(at).modifiedAt(at).build()));
		}
		for (long[] u : left)
		{
			out.add(d.toBuilder().id(u[0] == d.getFrom() ? d.getId() : MigrationBuild.heldId(d.getAccount(), Refs.id(d.getRefs().get(0)), u[0]))
				.from(u[0]).to(u[1]).modifiedAt(at).build());
		}
		return out;
	}

	/**
	 * Another PC's player said that units aren't there any more, and that PC didn't know yet that something had used them here: a sale, a
	 * recipe flip, a loss, a move to another account. What was used was there: it stays noted, as if the player had said it here ({@link
	 * #answered}).
	 *
	 * @param now    the notes as they are here
	 * @param pulled the other PC's lines
	 * @return the notes to add
	 */
	static List<DecisionRecord> usedHere(Collection<? extends LedgerRecord> now, Collection<? extends LedgerRecord> pulled, AccountStore store,
		Set<Long> dead, long at) throws IOException
	{
		List<LedgerRecord> both = new ArrayList<>(now);
		pulled.stream().filter(Edits::isStillHeld).forEach(both::add);
		if (both.size() == now.size())
		{
			return Collections.emptyList();
		}
		Map<String, DecisionRecord> last = last(both);
		Map<String, List<long[]>> after = units(notes(both));
		List<DecisionRecord> lost = new ArrayList<>();
		for (DecisionRecord d : notes(now))
		{
			String ref = d.getRefs().get(0);
			for (long[] u : without(Collections.singletonList(new long[]{d.getFrom(), d.getTo()}), after.getOrDefault(ref, Collections.emptyList())))
			{
				lost.add(d.toBuilder().from(u[0]).to(u[1]).build());
			}
		}
		Map<String, List<long[]>> used = new HashMap<>();
		if (!lost.isEmpty())
		{
			Set<Integer> items = new HashSet<>();
			lost.forEach(d -> items.add(d.getItemId()));
			used = used(sink -> store.loadItems(items, sink), dead, lost);
		}
		List<DecisionRecord> out = new ArrayList<>();
		for (DecisionRecord d : lost)
		{
			List<long[]> all = Collections.singletonList(new long[]{d.getFrom(), d.getTo()});
			for (long[] u : without(all, without(all, used.getOrDefault(d.getRefs().get(0), Collections.emptyList()))))
			{
				String id = MigrationBuild.heldId(d.getAccount(), Refs.id(d.getRefs().get(0)), u[0]);
				DecisionRecord was = last.get(id);
				out.add(d.toBuilder().id(id).from(u[0]).to(u[1]).revertedAt(null).modifiedAt(Math.max(at, was == null ? 0 : Edits.changedAt(was) + 1)).build());
			}
		}
		return out;
	}

	/**
	 * Closings of what the player said to have still and doesn't have any more. A rebuild only closes what its own 1.x file has, and the note can
	 * be about another PC's purchase, or this PC's upgrade can be a later one than the one that counts. So they are made of the notes.
	 *
	 * @param notes  all of the account's
	 * @param closed the units that are closed, or were until something else than such a note ended it. By ref
	 * @param ids    taken ones
	 * @param like   what every closing of the account has
	 */
	static List<StoredRecord> closings(Collection<? extends LedgerRecord> notes, Map<String, List<long[]>> closed, AccountStore store, Set<Long> dead,
		Set<String> ids, TransactionRecord like, long now) throws IOException
	{
		Map<String, List<long[]>> open = new java.util.TreeMap<>();
		takenBack(notes).forEach((ref, of) -> open.put(ref, joined(without(of, closed.getOrDefault(ref, Collections.emptyList())))));
		open.values().removeIf(List::isEmpty);
		if (open.isEmpty())
		{
			return Collections.emptyList();
		}
		List<DecisionRecord> of = new ArrayList<>(last(notes).values());
		of.removeIf(d -> !open.containsKey(d.getRefs().get(0)));
		Set<Integer> items = new HashSet<>();
		of.forEach(d -> items.add(d.getItemId()));
		Map<String, List<long[]>> used = used(sink -> store.loadItems(items, sink), dead, of);
		Map<String, FillRecord> fills = new HashMap<>();
		store.loadItems(items, e ->
		{
			if (e.getRecord() instanceof FillRecord && open.containsKey(((FillRecord) e.getRecord()).ref()) && !dead.contains(e.getPosition()))
			{
				fills.put(((FillRecord) e.getRecord()).ref(), (FillRecord) e.getRecord());
			}
		});
		List<StoredRecord> out = new ArrayList<>();
		open.forEach((ref, units) ->
		{
			FillRecord f = fills.get(ref);
			List<long[]> left = f == null ? Collections.emptyList()
				: without(without(units, used.getOrDefault(ref, Collections.emptyList())), f.getQty(), Long.MAX_VALUE);
			if (left.isEmpty())
			{
				return;
			}
			// (by the purchase: two PCs that both make it make the same one)
			String id = MigrationBuild.Closings.next("lc-" + java.util.UUID.nameUUIDFromBytes((like.getAccount() + "|" + ref).getBytes(StandardCharsets.UTF_8)), ids);
			ids.add(id);
			TransactionRecord.TransactionRecordBuilder x = like.toBuilder().id(id).openedAt(Math.min(f.getAtMin(), like.getClosedAt()));
			long cost = 0;
			for (long[] u : left)
			{
				x.input(Leg.of(ref, u[0], u[1]));
				cost += Shares.share(f.getSpent(), u[0], u[1], f.getQty());
			}
			int item = of.stream().filter(d -> d.getRefs().get(0).equals(ref)).findFirst().get().getItemId();
			out.add(StoredRecord.of(now, new int[]{item}, x.cost(cost).build()));
		});
		return out;
	}

	/** The same units, each once and in order. */
	private static List<long[]> joined(List<long[]> units)
	{
		List<long[]> sorted = new ArrayList<>(units), out = new ArrayList<>();
		sorted.sort((a, b) -> Long.compare(a[0], b[0]));
		for (long[] u : sorted)
		{
			long[] last = out.isEmpty() ? null : out.get(out.size() - 1);
			if (last != null && u[0] <= last[1])
			{
				last[1] = Math.max(last[1], u[1]);
			}
			else
			{
				out.add(u.clone());
			}
		}
		return out;
	}

	/** The units of purchases with notes that a result of 1.x's or 2.0's uses, but for those that closed old stock. By ref. */
	static Map<String, List<long[]>> used(AccountStore store, Set<Long> dead, Collection<DecisionRecord> notes) throws IOException
	{
		return used(store::loadAll, dead, notes);
	}

	private interface Lines
	{
		void read(AccountStore.Sink sink) throws IOException;
	}

	private static Map<String, List<long[]>> used(Lines lines, Set<Long> dead, Collection<DecisionRecord> notes) throws IOException
	{
		Map<String, List<long[]>> out = new HashMap<>();
		Set<String> refs = units(notes).keySet();
		if (refs.isEmpty())
		{
			return out;
		}
		Map<String, TransactionRecord> live = new HashMap<>();
		Set<String> voided = new HashSet<>();
		lines.read(e ->
		{
			if (dead.contains(e.getPosition()))
			{
				return;
			}
			if (e.getRecord() instanceof VoidRecord)
			{
				voided.add(((VoidRecord) e.getRecord()).getTransactionId());
			}
			else if (e.getRecord() instanceof TransactionRecord)
			{
				TransactionRecord x = (TransactionRecord) e.getRecord();
				if (!(x.getMethod() == Method.LEGACY && x.getType() == TxKind.WRITEOFF) && x.getInputs().stream().anyMatch(l -> refs.contains(l.getRef())))
				{
					live.put(x.getId(), x);
				}
			}
		});
		live.keySet().removeAll(voided);
		live.values().forEach(x -> x.getInputs().stream().filter(l -> refs.contains(l.getRef()))
			.forEach(l -> out.computeIfAbsent(l.getRef(), k -> new ArrayList<>()).add(new long[]{l.getFrom(), l.getTo()})));
		return out;
	}

	/** Whether the upgrade put units the player still has in this pool. */
	static boolean isMove(LedgerRecord r)
	{
		return r instanceof DecisionRecord && ((DecisionRecord) r).getOp() == DecisionOp.MOVE && ((DecisionRecord) r).getOrigin() == Origin.MIGRATION
			&& ((DecisionRecord) r).isActive() && ((DecisionRecord) r).getId().startsWith("ci-");
	}

	/** The moves of the earlier answer that the new one didn't make again, taken back: another PC and osrs.cloud have them. */
	static List<StoredRecord> takenBack(AccountStore store, List<StoredRecord> moves, long now) throws IOException
	{
		if (moves.isEmpty())
		{
			return moves;
		}
		Set<String> made = new HashSet<>();
		store.loadAll(e ->
		{
			if (isMove(e.getRecord()))
			{
				made.add(((DecisionRecord) e.getRecord()).getId());
			}
		});
		List<StoredRecord> out = new ArrayList<>();
		for (StoredRecord s : moves)
		{
			DecisionRecord d = (DecisionRecord) s.getRecord();
			long at = Math.max(now, Edits.changedAt(d) + 1);
			if (!made.contains(d.getId()))
			{
				out.add(StoredRecord.of(s.getArrivedAt(), s.getItems(), d.toBuilder().revertedAt(at).modifiedAt(at).build()));
			}
		}
		return out;
	}

	static List<LedgerRecord> records(Collection<StoredRecord> lines)
	{
		List<LedgerRecord> out = new ArrayList<>();
		lines.forEach(s -> out.add(s.getRecord()));
		return out;
	}

	private static List<long[]> without(List<long[]> free, List<long[]> taken)
	{
		for (long[] u : taken)
		{
			free = without(free, u[0], u[1]);
		}
		return free;
	}

	/** What is left of ranges of units. */
	static List<long[]> without(List<long[]> free, long from, long to)
	{
		List<long[]> out = new ArrayList<>();
		for (long[] u : free)
		{
			if (u[0] < Math.min(u[1], from))
			{
				out.add(new long[]{u[0], Math.min(u[1], from)});
			}
			if (Math.max(u[0], to) < u[1])
			{
				out.add(new long[]{Math.max(u[0], to), u[1]});
			}
		}
		return out;
	}
}
