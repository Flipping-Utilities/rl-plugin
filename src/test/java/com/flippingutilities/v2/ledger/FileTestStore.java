package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A disk-backed {@link LedgerStore} for the memory budget tests (a stand-in for W1's store, which owns the real
 * format): one append-only file per account, with in-memory offsets per item, per arrival month and for choices, so
 * the engine's loads read only what they need and nothing of the journal stays on the heap.
 */
public final class FileTestStore implements LedgerStore
{
	private final Path dir;
	private final Map<String, Journal> journals = new HashMap<>();

	private static final class Journal
	{
		final Path file;
		long size;
		long nextPosition = 1;
		final Map<Integer, long[]> byItem = new HashMap<>();
		final Map<Integer, Integer> byItemCount = new HashMap<>();
		/** epoch month → offset of its first line. */
		final TreeMap<Integer, Long> months = new TreeMap<>();
		long[] choices = new long[16];
		int choiceCount;

		Journal(Path file)
		{
			this.file = file;
		}

		void index(long offset, int[] items, int month, boolean choice)
		{
			months.putIfAbsent(month, offset);
			for (int i : items)
			{
				long[] a = byItem.get(i);
				int n = byItemCount.getOrDefault(i, 0);
				if (a == null)
				{
					a = new long[4];
				}
				else if (n == a.length)
				{
					a = Arrays.copyOf(a, n * 2);
				}
				a[n] = offset;
				byItem.put(i, a);
				byItemCount.put(i, n + 1);
			}
			if (choice)
			{
				if (choiceCount == choices.length)
				{
					choices = Arrays.copyOf(choices, choiceCount * 2);
				}
				choices[choiceCount++] = offset;
			}
		}
	}

	public FileTestStore(Path dir) throws IOException
	{
		this.dir = dir;
		Files.createDirectories(dir);
		try (Stream<Path> s = Files.list(dir))
		{
			for (Path p : s.filter(Files::isDirectory).collect(Collectors.toList()))
			{
				Journal j = journal(p.getFileName().toString());
				if (Files.exists(j.file))
				{
					reindex(j);
				}
			}
		}
	}

	private Journal journal(String account) throws IOException
	{
		Journal j = journals.get(account);
		if (j == null)
		{
			Path d = dir.resolve(account);
			Files.createDirectories(d);
			j = new Journal(d.resolve("journal.jsonl"));
			journals.put(account, j);
		}
		return j;
	}

	private void reindex(Journal j) throws IOException
	{
		try (InputStream in = Files.newInputStream(j.file))
		{
			long offset = 0;
			ByteArrayOutputStream line = new ByteArrayOutputStream(512);
			byte[] buf = new byte[1 << 16];
			int n;
			while ((n = in.read(buf)) > 0)
			{
				for (int i = 0; i < n; i++)
				{
					if (buf[i] == '\n')
					{
						StoredRecord s = parse(line.toString("UTF-8"));
						j.index(offset, s.getItems(), IndexMath.epochMonth(s.getArrivedAt()), isChoice(s.getRecord()));
						j.nextPosition = s.getPosition() + 1;
						offset += line.size() + 1;
						line.reset();
					}
					else
					{
						line.write(buf[i]);
					}
				}
			}
			j.size = offset;
		}
	}

	private static boolean isChoice(LedgerRecord r)
	{
		return r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof AccountRecord;
	}

	@SuppressWarnings("deprecation")
	private static StoredRecord parse(String line)
	{
		JsonObject o = new JsonParser().parse(line).getAsJsonObject();
		JsonArray it = o.getAsJsonArray("it");
		int[] items = new int[it.size()];
		for (int i = 0; i < items.length; i++)
		{
			items[i] = it.get(i).getAsInt();
		}
		return new StoredRecord(o.get("p").getAsLong(), o.get("ar").getAsLong(), items,
			RecordCodec.fromJson(o.getAsJsonObject("r")));
	}

	private static String format(StoredRecord s)
	{
		StringBuilder b = new StringBuilder(256);
		b.append("{\"p\":").append(s.getPosition()).append(",\"ar\":").append(s.getArrivedAt()).append(",\"it\":[");
		for (int i = 0; i < s.getItems().length; i++)
		{
			b.append(i == 0 ? "" : ",").append(s.getItems()[i]);
		}
		return b.append("],\"r\":").append(RecordCodec.encode(s.getRecord())).append("}\n").toString();
	}

	@Override
	public synchronized List<String> accounts()
	{
		return new ArrayList<>(new TreeMap<>(journals).keySet());
	}

	@Override
	public synchronized List<StoredRecord> append(String account, List<StoredRecord> batch) throws IOException
	{
		Journal j = journal(account);
		List<StoredRecord> out = new ArrayList<>(batch.size());
		ByteArrayOutputStream bytes = new ByteArrayOutputStream(batch.size() * 256);
		long offset = j.size;
		for (StoredRecord s : batch)
		{
			StoredRecord p = s.withPosition(j.nextPosition++);
			byte[] line = format(p).getBytes(StandardCharsets.UTF_8);
			j.index(offset, p.getItems(), IndexMath.epochMonth(p.getArrivedAt()), isChoice(p.getRecord()));
			offset += line.length;
			bytes.write(line);
			out.add(p);
		}
		Files.write(j.file, bytes.toByteArray(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		j.size = offset;
		return out;
	}

	@Override
	public synchronized void loadHot(String account, YearMonth fromMonth, RecordSink sink) throws IOException
	{
		Journal j = journals.get(account);
		if (j == null)
		{
			return;
		}
		int m = fromMonth.getYear() * 12 + fromMonth.getMonthValue() - 1;
		Map.Entry<Integer, Long> first = j.months.ceilingEntry(m);
		long start = first == null ? j.size : first.getValue();
		try (RandomAccessFile raf = new RandomAccessFile(j.file.toFile(), "r"))
		{
			for (int i = 0; i < j.choiceCount && j.choices[i] < start; i++)
			{
				sink.accept(parse(readLine(raf, j.choices[i])));
			}
		}
		stream(j, start, j.size, sink);
	}

	@Override
	public synchronized void loadItem(String account, int itemId, RecordSink sink) throws IOException
	{
		Journal j = journals.get(account);
		long[] offs = j == null ? null : j.byItem.get(itemId);
		if (offs == null)
		{
			return;
		}
		int n = j.byItemCount.get(itemId);
		try (RandomAccessFile raf = new RandomAccessFile(j.file.toFile(), "r"))
		{
			for (int i = 0; i < n; i++)
			{
				sink.accept(parse(readLine(raf, offs[i])));
			}
		}
	}

	@Override
	public synchronized void loadMonths(String account, YearMonth from, YearMonth to, RecordSink sink) throws IOException
	{
		Journal j = journals.get(account);
		if (j == null)
		{
			return;
		}
		int fm = from.getYear() * 12 + from.getMonthValue() - 1;
		int tm = to.getYear() * 12 + to.getMonthValue() - 1;
		Map.Entry<Integer, Long> a = j.months.ceilingEntry(fm);
		Map.Entry<Integer, Long> b = j.months.ceilingEntry(tm + 1);
		stream(j, a == null ? j.size : a.getValue(), b == null ? j.size : b.getValue(), sink);
	}

	@Override
	public synchronized void loadAll(String account, RecordSink sink) throws IOException
	{
		Journal j = journals.get(account);
		if (j != null)
		{
			stream(j, 0, j.size, sink);
		}
	}

	private static void stream(Journal j, long from, long to, RecordSink sink) throws IOException
	{
		if (from >= to)
		{
			return;
		}
		try (InputStream in = Files.newInputStream(j.file))
		{
			long skipped = 0;
			while (skipped < from)
			{
				skipped += in.skip(from - skipped);
			}
			BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 1 << 16);
			long pos = from;
			String line;
			while (pos < to && (line = r.readLine()) != null)
			{
				pos += line.getBytes(StandardCharsets.UTF_8).length + 1;
				sink.accept(parse(line));
			}
		}
	}

	private static String readLine(RandomAccessFile raf, long offset) throws IOException
	{
		raf.seek(offset);
		ByteArrayOutputStream out = new ByteArrayOutputStream(256);
		byte[] buf = new byte[512];
		while (true)
		{
			int n = raf.read(buf);
			if (n <= 0)
			{
				break;
			}
			for (int i = 0; i < n; i++)
			{
				if (buf[i] == '\n')
				{
					out.write(buf, 0, i);
					return out.toString("UTF-8");
				}
			}
			out.write(buf, 0, n);
		}
		return out.toString("UTF-8");
	}

	@Override
	public synchronized Optional<DerivedState> loadDerived(String account) throws IOException
	{
		Path p = dir.resolve(account).resolve("derived.json");
		if (!Files.exists(p))
		{
			return Optional.empty();
		}
		try (BufferedReader r = Files.newBufferedReader(p, StandardCharsets.UTF_8))
		{
			return Optional.ofNullable(new Gson().fromJson(r, DerivedState.class));
		}
	}

	@Override
	public synchronized void saveDerived(String account, DerivedState state) throws IOException
	{
		Path d = dir.resolve(account);
		Files.createDirectories(d);
		Path tmp = d.resolve("derived.json.tmp");
		try (java.io.Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8))
		{
			new Gson().toJson(state, w);
		}
		Files.move(tmp, d.resolve("derived.json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
	}

	@Override
	public synchronized List<StoredRecord> appendProfile(List<StoredRecord> batch) throws IOException
	{
		Path p = dir.resolve("profile.jsonl");
		StringBuilder b = new StringBuilder();
		List<StoredRecord> out = new ArrayList<>();
		for (StoredRecord s : batch)
		{
			StoredRecord x = s.withPosition(System.nanoTime());
			b.append(format(x));
			out.add(x);
		}
		Files.write(p, b.toString().getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		return out;
	}

	@Override
	public synchronized void loadProfile(RecordSink sink) throws IOException
	{
		Path p = dir.resolve("profile.jsonl");
		if (!Files.exists(p))
		{
			return;
		}
		for (String line : Files.readAllLines(p, StandardCharsets.UTF_8))
		{
			if (!line.isEmpty())
			{
				sink.accept(parse(line));
			}
		}
	}

	/** Bytes of the journal (report). */
	public synchronized long journalBytes(String account)
	{
		Journal j = journals.get(account);
		return j == null ? 0 : j.size;
	}

	/** Lines indexed for an item (report). */
	synchronized int itemLines(String account, int item)
	{
		Journal j = journals.get(account);
		return j == null ? 0 : j.byItemCount.getOrDefault(item, 0);
	}
}
