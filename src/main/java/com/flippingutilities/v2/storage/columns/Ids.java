package com.flippingutilities.v2.storage.columns;

import java.util.HashMap;
import java.util.Map;

/**
 * The ids a row group's lines name (trades, transactions, decisions...), numbered in order of first use. Ids are most of
 * a closed month's size, and random, so each uuid is stored once, as its bytes; every use of an id is a small number.
 *
 * <p>{@link Column#ID} describes each new id: a prefix (often none) before a uuid, new or used by an earlier id
 * ({@code rd-<uuid>} in a decision, {@code <uuid>} alone in text), or any other string whole.
 */
final class Ids
{
	private static final int WHOLE_TEXT = 0, NEW_UUID = 1, KNOWN_UUID = 2;

	private Ids()
	{
	}

	static final class Out
	{
		private final ColumnOut uuids;
		private final ColumnOut uuid6;
		private final ColumnOut uuid8;
		private final ColumnOut described;
		private final ColumnOut reused;
		private final Texts.Out texts;
		private final Map<String, Integer> numbers = new HashMap<>();
		private final Map<String, Integer> uuidNumbers = new HashMap<>();

		Out(GroupOut g)
		{
			this.uuids = g.at(Column.UUID);
			this.uuid6 = g.at(Column.UUID_6);
			this.uuid8 = g.at(Column.UUID_8);
			this.described = g.at(Column.ID);
			this.reused = g.at(Column.ID_UUID);
			this.texts = g.texts;
		}

		int size()
		{
			return numbers.size();
		}

		/** The id's number, a new one at its first use. */
		int number(String id)
		{
			Integer known = numbers.get(id);
			if (known != null)
			{
				return known;
			}
			int number = numbers.size();
			numbers.put(id, number);
			if (!Uuids.endOf(id))
			{
				described.count((long) texts.number(id) << 2 | WHOLE_TEXT);
				return number;
			}
			int at = id.length() - Uuids.TEXT;
			long prefix = (long) texts.number(id.substring(0, at)) << 2;
			String uuid = at == 0 ? id : id.substring(at);
			Integer used = uuidNumbers.get(uuid);
			if (used != null)
			{
				described.count(prefix | KNOWN_UUID);
				reused.count(uuidNumbers.size() - used);
				return number;
			}
			uuidNumbers.put(uuid, uuidNumbers.size());
			described.count(prefix | NEW_UUID);
			Uuids.write(uuids, uuid6, uuid8, uuid);
			return number;
		}

		/** Writes a use of the id: 0 for a new one, else how many ids back it is. */
		int use(ColumnOut column, String id)
		{
			int before = numbers.size();
			int number = number(id);
			column.count(number == before ? 0 : before - number);
			return number;
		}
	}

	static final class In
	{
		private final String[] texts;
		private final ColumnIn uuids;
		private final ColumnIn uuid6;
		private final ColumnIn uuid8;
		/** Per id: its whole text or its prefix, and its uuid's number (-1: whole text). */
		private final int[] text;
		private final int[] uuid;
		private final String[] made;
		/** Ids met so far by the rows read in order. */
		private int met;

		In(GroupIn g, int size)
		{
			this.texts = g.texts;
			this.uuids = g.at(Column.UUID);
			this.uuid6 = g.at(Column.UUID_6);
			this.uuid8 = g.at(Column.UUID_8);
			ColumnIn described = g.at(Column.ID);
			ColumnIn reused = g.at(Column.ID_UUID);
			this.text = new int[size];
			this.uuid = new int[size];
			this.made = new String[size];
			int known = 0;
			for (int i = 0; i < size; i++)
			{
				int d = described.size();
				text[i] = d >>> 2;
				int kind = d & 3;
				uuid[i] = kind == WHOLE_TEXT ? -1 : kind == NEW_UUID ? known++ : known - reused.size();
			}
		}

		/** Reads a use written by {@link Out#use}. */
		int use(ColumnIn column)
		{
			int back = column.size();
			return back == 0 ? met++ : met - back;
		}

		/** The number the next new id gets. */
		int met()
		{
			return met;
		}

		/** Goes on from here: a text row says where it is ({@link TextColumns}), for reads that skip the other rows. */
		void met(int number)
		{
			met = number;
		}

		String text(int number)
		{
			String s = made[number];
			if (s == null)
			{
				String t = texts[text[number]];
				s = uuid[number] < 0 ? t : Uuids.text(t, uuids, uuid6, uuid8, uuid[number]);
				made[number] = s;
			}
			return s;
		}
	}
}
