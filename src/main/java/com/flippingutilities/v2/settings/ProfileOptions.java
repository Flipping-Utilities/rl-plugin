package com.flippingutilities.v2.settings;

import com.flippingutilities.model.Option;
import com.flippingutilities.v2.ingame.Hotkey;
import com.flippingutilities.v2.ingame.LiveOptions;
import com.flippingutilities.v2.ingame.OptionMigration;
import com.flippingutilities.v2.storage.AtomicFiles;
import com.flippingutilities.v2.storage.SpecialFiles;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The profile's options: {@code accountwide.json} in the game folder (the plugin directory, or its hardcore folder),
 * the same file 1.x used for its account-wide data. It is edited as a JSON tree: 2.0 reads and writes the keys it
 * knows (the offer setup {@code options} and their migration flags, custom recipes through {@code v2.recipes
 * .RecipeService}) and every other key (1.x panel sections, the slot setting, the legacy api token…) is written back
 * as it was read, so going back to 1.x loses nothing.
 * <p>
 * <b>Several clients.</b> Every RuneLite client on the profile has its own copy. A save re-reads the file under a lock
 * ({@code accountwide.lock}: no {@code .json} suffix, so 1.x never mistakes it for an account) and writes only the keys
 * this client changed since its last save; the keys another client changed meanwhile are taken in. Two clients that
 * change different options both keep their change. {@link #reloadIfChanged} takes in another client's save.
 * <p>
 * Threading: getters are any thread and cheap ({@link #options()} is a published immutable list). Edits are any
 * thread and never block: the write runs on {@code io} ({@link #saveLater}). {@link #load}, {@link #save} and
 * {@link #reloadIfChanged} read or write the disk: never on the EDT or the client thread.
 */
@Slf4j
public final class ProfileOptions implements LiveOptions
{
	public static final String FILE = SpecialFiles.ACCOUNT_WIDE;
	static final String LOCK_FILE = "accountwide.lock";
	public static final String OPTIONS = "options";
	static final String ADD_V2_OPTIONS = "shouldAddV2Options";
	static final String MAKE_NEW_ADDITIONS = "shouldMakeNewAdditions";
	static final String INSTA_PENDING = "pendingInstaMigrationNotice";
	static final String INSTA_NOTICE = "instaMigrationNotice";
	/** The custom recipes (owned by {@code v2.recipes.RecipeService}). */
	public static final String CUSTOM_RECIPES = "customRecipes";
	/** The recipes removed here, by their 1.x key (owned by {@code v2.recipes.RecipeService}). */
	public static final String REMOVED_RECIPES = "removedRecipes";
	/**
	 * Keys only 2.0 writes. A released 1.x client saves accountwide.json whole, from its own fields, so its save drops
	 * them: they are kept from this client's copy (and from {@link #KEEP_FILE} at the next start) instead.
	 */
	static final Set<String> V2_ONLY = Collections.unmodifiableSet(new LinkedHashSet<>(java.util.Arrays.asList(
		CUSTOM_RECIPES, REMOVED_RECIPES, ADD_V2_OPTIONS, INSTA_PENDING, INSTA_NOTICE)));
	/**
	 * 2.0's copy of its own keys and of the options with their hotkeys (1.x drops {@code keyCode} and
	 * {@code modifiers}), written with every save; what a 1.x save dropped comes back from it at the next start. A
	 * {@code .special.json}: 1.x never reads or writes it.
	 */
	static final String KEEP_FILE = SpecialFiles.fileName("profile-options");
	/** How long a save waits for another client's save of the same file. */
	private static final long LOCK_WAIT_MS = 2_000;
	private static final Type OPTION_LIST = new TypeToken<List<Option>>()
	{
	}.getType();
	/** One in-process lock per file: Java refuses two overlapping file locks in one JVM. */
	private static final Map<String, ReentrantLock> IN_PROCESS = new ConcurrentHashMap<>();

	private final Filepath dir;
	private final Gson gson;
	private final Executor io;
	/** Guarded by this. */
	private JsonObject root;
	/** Keys changed here since the last save. Guarded by this. */
	private final Set<String> dirty = new LinkedHashSet<>();
	private volatile List<Option> options = Collections.emptyList();
	/** Size and modification time of the file as last read or written here (to skip reloading our own save). */
	private volatile long seenSize = -1;
	private volatile long seenModified = -1;
	private final java.util.concurrent.atomic.AtomicBoolean saveQueued = new java.util.concurrent.atomic.AtomicBoolean();
	private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
	/** {@link #KEEP_FILE} is missing or behind: the next save writes it even with nothing dirty. */
	private volatile boolean keepStale;
	/** Size and modification time of the unreadable file last copied aside (one copy per version of it). */
	private volatile long[] keptUnreadable = {-2, -2};

	private ProfileOptions(Filepath dir, Gson gson, Executor io, JsonObject root)
	{
		this.dir = dir;
		this.gson = gson;
		this.io = io;
		this.root = root;
	}

	/**
	 * Reads {@code accountwide.json} of {@code dir} (an unreadable or missing file starts empty), fills in the option
	 * defaults and runs the option migrations. When those changed anything, a save is queued. Off the EDT and the
	 * client thread.
	 *
	 * @param io where saves run (one thread is enough); null saves on the calling thread
	 */
	public static ProfileOptions load(Filepath dir, Gson gson, Executor io)
	{
		Filepath file = dir.joinSegment(FILE);
		JsonObject tree = readTree(file);
		JsonObject kept = readTree(dir.joinSegment(KEEP_FILE));
		ProfileOptions p = new ProfileOptions(dir, gson, io, tree == null ? new JsonObject() : tree);
		if (tree == null && file.exists())
		{
			// unreadable, not missing: kept aside before the first save replaces it with what 2.0 knows
			p.keepUnreadable();
		}
		p.noteSeen();
		boolean changed;
		synchronized (p)
		{
			// what a 1.x save dropped since 2.0 last wrote the file
			Set<String> restored = kept == null ? Collections.emptySet() : keepDropped(p.root, kept);
			p.dirty.addAll(restored);
			changed = !restored.isEmpty();
			if (changed)
			{
				log.info("{}: took back 2.0's {} that a 1.x save dropped", FILE, restored);
			}
			changed |= p.applyDefaults();
			p.publish();
			p.keepStale = kept == null || !kept.equals(keepTree(p.root));
		}
		changed |= p.keepStale;
		if (changed)
		{
			p.saveLater();
		}
		return p;
	}

	/**
	 * Puts back into {@code incoming} (a tree a 1.x save may have written) what that save dropped, taken from
	 * {@code reference} (this client's tree, or {@link #KEEP_FILE}): the {@link #V2_ONLY} keys it lacks, and the hotkeys
	 * of the options it wrote without them (matched by side, source, modifier and legacy key; an option 1.x changed
	 * gets its hotkey from its legacy key).
	 *
	 * @return the keys changed in {@code incoming}
	 */
	static Set<String> keepDropped(JsonObject incoming, JsonObject reference)
	{
		Set<String> out = new LinkedHashSet<>();
		for (String k : V2_ONLY)
		{
			JsonElement r = reference.get(k);
			if (!incoming.has(k) && r != null && !r.isJsonNull())
			{
				incoming.add(k, r.deepCopy());
				out.add(k);
			}
		}
		JsonElement in = incoming.get(OPTIONS);
		if (in == null || !in.isJsonArray())
		{
			return out;
		}
		List<JsonObject> pool = new ArrayList<>();
		JsonElement ref = reference.get(OPTIONS);
		if (ref != null && ref.isJsonArray())
		{
			for (JsonElement e : ref.getAsJsonArray())
			{
				if (e.isJsonObject() && e.getAsJsonObject().has(KEY_CODE))
				{
					pool.add(e.getAsJsonObject());
				}
			}
		}
		boolean any = false;
		for (JsonElement e : in.getAsJsonArray())
		{
			if (!e.isJsonObject() || e.getAsJsonObject().has(KEY_CODE))
			{
				continue;
			}
			JsonObject o = e.getAsJsonObject();
			JsonObject match = null;
			for (JsonObject r : pool)
			{
				if (same(o, r, "isQuantityOption") && same(o, r, "property") && same(o, r, "modifier") && keyOf(o).equals(keyOf(r)))
				{
					match = r;
					break;
				}
			}
			int code = 0;
			int mods = 0;
			if (match != null)
			{
				pool.remove(match);
				code = intOf(match.get(KEY_CODE));
				mods = intOf(match.get(MODIFIERS));
			}
			else
			{
				Hotkey h = Hotkey.fromLegacyKey(keyOf(o));
				if (h != null)
				{
					code = h.getKeyCode();
					mods = h.getModifiers();
				}
			}
			o.addProperty(KEY_CODE, code);
			o.addProperty(MODIFIERS, mods);
			any = true;
		}
		if (any)
		{
			out.add(OPTIONS);
		}
		return out;
	}

	private static final String KEY_CODE = "keyCode";
	private static final String MODIFIERS = "modifiers";

	private static boolean same(JsonObject a, JsonObject b, String field)
	{
		return Objects.equals(a.get(field), b.get(field));
	}

	/** The legacy key; missing reads as "". */
	private static String keyOf(JsonObject o)
	{
		JsonElement k = o.get("key");
		return k == null || !k.isJsonPrimitive() ? "" : k.getAsString();
	}

	private static int intOf(JsonElement e)
	{
		try
		{
			return e == null || e.isJsonNull() ? 0 : e.getAsInt();
		}
		catch (RuntimeException ex)
		{
			return 0;
		}
	}

	/** What {@link #KEEP_FILE} holds of a tree: the {@link #V2_ONLY} keys and the options. */
	static JsonObject keepTree(JsonObject tree)
	{
		JsonObject out = new JsonObject();
		for (String k : V2_ONLY)
		{
			if (tree.has(k))
			{
				out.add(k, tree.get(k).deepCopy());
			}
		}
		if (tree.has(OPTIONS))
		{
			out.add(OPTIONS, tree.get(OPTIONS).deepCopy());
		}
		return out;
	}

	/**
	 * Copies an unreadable accountwide.json aside ({@code accountwide.corrupt-<ms>.backup.json}: 1.x skips
	 * {@code *.backup.json}) before 2.0 writes over it. Logged; never throws.
	 */
	private void keepUnreadable()
	{
		long[] now = stat(dir.joinSegment(FILE));
		if (java.util.Arrays.equals(now, keptUnreadable))
		{
			return;
		}
		keptUnreadable = now;
		String name = "accountwide.corrupt-" + System.currentTimeMillis() + ".backup.json";
		try
		{
			AtomicFiles.write(dir, name, AtomicFiles.read(dir.joinSegment(FILE)));
			log.warn("{} doesn't parse; kept as {} before it is written again", FILE, name);
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("couldn't keep a copy of the unreadable {}", FILE, e);
		}
	}

	/** The file's tree, or null when it is missing or doesn't parse (logged). */
	static JsonObject readTree(Filepath file)
	{
		if (!file.exists())
		{
			return null;
		}
		try
		{
			JsonElement e = new JsonParser().parse(new String(AtomicFiles.read(file), StandardCharsets.UTF_8));
			return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
		}
		catch (IOException | JsonParseException | IllegalStateException e)
		{
			log.warn("couldn't read {}; starting from defaults (the file is kept until the next save)", file.getFileName(), e);
			return null;
		}
	}

	/**
	 * Option defaults and migrations (what 1.x's {@code AccountWideData.setDefaults} did for options). Guarded by this.
	 *
	 * @return true when something changed
	 */
	private boolean applyDefaults()
	{
		List<Option> list = decodeOptions();
		boolean changed = false;
		boolean addV2 = bool(ADD_V2_OPTIONS, true);
		boolean makeNew = bool(MAKE_NEW_ADDITIONS, true);
		if (list.isEmpty())
		{
			list.addAll(OptionMigration.defaults());
			makeNew = false;
			addV2 = false;
			changed = true;
		}
		OptionMigration.Result m = OptionMigration.migrate(list, addV2);
		if (addV2)
		{
			addV2 = false;
			changed = true;
		}
		if (!m.migratedInsta.isEmpty())
		{
			setRaw(INSTA_PENDING, gson.toJsonTree(true));
			setRaw(INSTA_NOTICE, gson.toJsonTree(OptionMigration.noticeFor(m.migratedInsta)));
		}
		changed |= m.changed;
		boolean hasWiki = list.stream().anyMatch(o -> Option.WIKI_BUY.equals(o.getProperty()) || Option.WIKI_SELL.equals(o.getProperty()));
		if (makeNew && !hasWiki)
		{
			list.add(0, new Option("n", Option.WIKI_SELL, "+0", false));
			list.add(0, new Option("j", Option.WIKI_BUY, "+0", false));
			makeNew = false;
			changed = true;
		}
		if (changed)
		{
			setRaw(OPTIONS, gson.toJsonTree(list, OPTION_LIST));
			setRaw(ADD_V2_OPTIONS, gson.toJsonTree(addV2));
			setRaw(MAKE_NEW_ADDITIONS, gson.toJsonTree(makeNew));
		}
		return changed;
	}

	private List<Option> decodeOptions()
	{
		JsonElement e = root.get(OPTIONS);
		List<Option> list = null;
		try
		{
			list = e == null || e.isJsonNull() ? null : gson.fromJson(e, OPTION_LIST);
		}
		catch (JsonParseException | IllegalStateException ex)
		{
			log.warn("the saved offer setup options don't parse; using the defaults", ex);
		}
		List<Option> out = new ArrayList<>();
		if (list != null)
		{
			for (Option o : list)
			{
				if (o != null && o.getProperty() != null)
				{
					out.add(o);
				}
			}
		}
		return out;
	}

	private boolean bool(String key, boolean fallback)
	{
		JsonElement e = root.get(key);
		try
		{
			return e == null || e.isJsonNull() ? fallback : e.getAsBoolean();
		}
		catch (RuntimeException ex)
		{
			return fallback;
		}
	}

	/** Republishes the typed caches from the tree. Guarded by this. */
	private void publish()
	{
		List<Option> copy = new ArrayList<>();
		for (Option o : decodeOptions())
		{
			copy.add(copy(o));
		}
		options = Collections.unmodifiableList(copy);
	}

	private static Option copy(Option o)
	{
		return new Option(o.getKey(), o.getProperty(), o.getModifier(), o.isQuantityOption(), o.getKeyCode(), o.getModifiers());
	}

	/** Guarded by this. */
	private void setRaw(String key, JsonElement value)
	{
		JsonElement old = root.get(key);
		if (value == null || value.isJsonNull())
		{
			if (old != null)
			{
				root.remove(key);
				dirty.add(key);
			}
			return;
		}
		if (!value.equals(old))
		{
			root.add(key, value.deepCopy());
			dirty.add(key);
		}
	}

	// ================================================================== reads

	/** {@inheritDoc} Copies: changing one changes nothing here (edit through {@link #setOptions}). */
	@Override
	public List<Option> options()
	{
		return options;
	}

	@Override
	public String takeInstaMigrationNotice()
	{
		String notice;
		synchronized (this)
		{
			if (!bool(INSTA_PENDING, false))
			{
				return null;
			}
			JsonElement n = root.get(INSTA_NOTICE);
			notice = n == null || n.isJsonNull() ? null : n.getAsString();
			setRaw(INSTA_PENDING, gson.toJsonTree(false));
		}
		saveLater();
		return notice;
	}

	/** The value of {@code key} decoded as {@code type}, or null when missing or of another shape. A fresh copy. */
	public synchronized <T> T get(String key, Type type)
	{
		JsonElement e = root.get(key);
		if (e == null || e.isJsonNull())
		{
			return null;
		}
		try
		{
			return gson.fromJson(e, type);
		}
		catch (JsonParseException | IllegalStateException ex)
		{
			log.warn("{} in {} doesn't parse", key, FILE, ex);
			return null;
		}
	}

	/** A copy of the value of {@code key}, or null. */
	public synchronized JsonElement raw(String key)
	{
		JsonElement e = root.get(key);
		return e == null ? null : e.deepCopy();
	}

	/** A copy of the whole tree (the 1.x view of the file is decoded from it). */
	public synchronized JsonObject tree()
	{
		return root.deepCopy();
	}

	public Filepath directory()
	{
		return dir;
	}

	// ================================================================== edits

	/** Replaces the offer setup options (copied) and queues a save. */
	public void setOptions(List<Option> list)
	{
		List<Option> copy = new ArrayList<>();
		for (Option o : list)
		{
			copy.add(copy(o));
		}
		synchronized (this)
		{
			setRaw(OPTIONS, gson.toJsonTree(copy, OPTION_LIST));
			publish();
		}
		changed();
		saveLater();
	}

	/**
	 * Sets several keys at once (a null value removes its key) and queues one save: listeners see them all changed
	 * together, never one without the other.
	 */
	public void putAll(Map<String, ?> values)
	{
		synchronized (this)
		{
			for (Map.Entry<String, ?> e : values.entrySet())
			{
				Object value = e.getValue();
				setRaw(e.getKey(), value == null ? JsonNull.INSTANCE : value instanceof JsonElement ? (JsonElement) value : gson.toJsonTree(value));
			}
			if (values.containsKey(OPTIONS))
			{
				publish();
			}
		}
		changed();
		saveLater();
	}

	/** Sets {@code key} to {@code value} (null removes it) and queues a save. */
	public void put(String key, Object value)
	{
		boolean typed;
		synchronized (this)
		{
			setRaw(key, value == null ? JsonNull.INSTANCE : value instanceof JsonElement ? (JsonElement) value : gson.toJsonTree(value));
			typed = OPTIONS.equals(key);
			if (typed)
			{
				publish();
			}
		}
		changed();
		saveLater();
	}

	/**
	 * The 1.x layer saved its account-wide data: the keys it changed since it read {@code base} are taken in (a
	 * three-way merge, so a stale 1.x copy never overwrites what 2.0 changed meanwhile). Queues a save when anything
	 * changed.
	 *
	 * @return true when something changed
	 */
	public boolean absorb(JsonObject legacy, JsonObject base)
	{
		boolean any = false;
		synchronized (this)
		{
			Set<String> keys = new HashSet<>(legacy.keySet());
			keys.addAll(base.keySet());
			for (String k : keys)
			{
				JsonElement now = legacy.get(k);
				if (Objects.equals(now, base.get(k)))
				{
					continue;
				}
				JsonElement before = root.get(k);
				setRaw(k, now == null ? JsonNull.INSTANCE : now);
				any |= !Objects.equals(before, root.get(k));
			}
			if (any)
			{
				publish();
			}
		}
		if (any)
		{
			changed();
			saveLater();
		}
		return any;
	}

	public void addListener(Runnable l)
	{
		listeners.add(l);
	}

	public void removeListener(Runnable l)
	{
		listeners.remove(l);
	}

	private void changed()
	{
		for (Runnable l : listeners)
		{
			try
			{
				l.run();
			}
			catch (RuntimeException e)
			{
				log.warn("a profile options listener failed", e);
			}
		}
	}

	// ================================================================== disk

	/** Queues a {@link #save} on {@code io} (at most one queued at a time). */
	public void saveLater()
	{
		if (io == null)
		{
			saveQuietly();
			return;
		}
		if (saveQueued.compareAndSet(false, true))
		{
			try
			{
				io.execute(() ->
				{
					saveQueued.set(false);
					saveQuietly();
				});
			}
			catch (RuntimeException e)
			{
				// the executor is shut down (plugin stopping): save here
				saveQueued.set(false);
				saveQuietly();
			}
		}
	}

	private void saveQuietly()
	{
		try
		{
			save();
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("couldn't save {}; trying again at the next change", FILE, e);
		}
	}

	/** True when keys changed here wait for a save. */
	public synchronized boolean hasUnsavedChanges()
	{
		return !dirty.isEmpty();
	}

	/**
	 * Writes the keys changed here since the last save into the file as it is on disk now (another client's changes
	 * are kept and taken in). Off the EDT and the client thread. A failed write keeps the keys changed for the next
	 * save.
	 */
	public void save() throws IOException
	{
		ReentrantLock local = IN_PROCESS.computeIfAbsent(dir.joinSegment(FILE).toString(), k -> new ReentrantLock());
		try
		{
			if (!local.tryLock(LOCK_WAIT_MS, TimeUnit.MILLISECONDS))
			{
				throw new IOException("another save of " + FILE + " is taking too long");
			}
		}
		catch (InterruptedException e)
		{
			Thread.currentThread().interrupt();
			throw new java.io.InterruptedIOException("interrupted while waiting to save " + FILE);
		}
		try (FileChannel ch = dir.joinSegment(LOCK_FILE).openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE);
			FileLock ignored = fileLock(ch))
		{
			Set<String> keys;
			JsonObject mine = new JsonObject();
			synchronized (this)
			{
				if (dirty.isEmpty() && !keepStale)
				{
					return;
				}
				keys = new LinkedHashSet<>(dirty);
				dirty.clear();
				for (String k : keys)
				{
					JsonElement v = root.get(k);
					if (v != null)
					{
						mine.add(k, v.deepCopy());
					}
				}
			}
			try
			{
				Filepath file = dir.joinSegment(FILE);
				JsonObject disk = readTree(file);
				if (disk == null)
				{
					if (file.exists())
					{
						keepUnreadable();
					}
					// missing or unreadable: everything this client knows is written, not only its changes
					synchronized (this)
					{
						disk = root.deepCopy();
					}
				}
				else
				{
					// a 1.x save since: what it dropped of 2.0's is written back, not lost
					synchronized (this)
					{
						keys.addAll(keepDropped(disk, root));
					}
				}
				for (String k : keys)
				{
					if (mine.has(k))
					{
						disk.add(k, mine.get(k));
					}
					else
					{
						disk.remove(k);
					}
				}
				if (!keys.isEmpty())
				{
					AtomicFiles.write(dir, FILE, gson.toJson(disk).getBytes(StandardCharsets.UTF_8));
					noteSeen();
				}
				AtomicFiles.write(dir, KEEP_FILE, gson.toJson(keepTree(disk)).getBytes(StandardCharsets.UTF_8));
				keepStale = false;
				takeIn(disk);
			}
			catch (IOException | RuntimeException e)
			{
				synchronized (this)
				{
					dirty.addAll(keys);
				}
				throw e;
			}
		}
		finally
		{
			local.unlock();
		}
	}

	/** Another client's save, or our own: takes in the keys not changed here since. */
	private void takeIn(JsonObject disk)
	{
		boolean any = false;
		boolean resave;
		synchronized (this)
		{
			// a 1.x client's save drops 2.0's keys and hotkeys: this client's stay, and are written back
			Set<String> restored = keepDropped(disk, root);
			restored.removeIf(dirty::contains);
			Set<String> keys = new HashSet<>(root.keySet());
			keys.addAll(disk.keySet());
			for (String k : keys)
			{
				if (dirty.contains(k))
				{
					continue;
				}
				JsonElement d = disk.get(k);
				if (!Objects.equals(d, root.get(k)))
				{
					any = true;
					if (d == null)
					{
						root.remove(k);
					}
					else
					{
						root.add(k, d.deepCopy());
					}
				}
			}
			if (any)
			{
				publish();
			}
			dirty.addAll(restored);
			resave = !restored.isEmpty();
			if (resave)
			{
				log.info("{}: a 1.x save dropped 2.0's {}; writing them back", FILE, restored);
			}
		}
		if (any)
		{
			changed();
		}
		if (resave)
		{
			saveLater();
		}
	}

	/**
	 * Takes in another client's save when the file changed since this client last read or wrote it (keys changed here
	 * and not saved yet stay as they are). Off the EDT and the client thread.
	 *
	 * @return true when the file had changed
	 */
	public boolean reloadIfChanged()
	{
		Filepath file = dir.joinSegment(FILE);
		long[] now = stat(file);
		if (now[0] == seenSize && now[1] == seenModified)
		{
			return false;
		}
		JsonObject disk = readTree(file);
		if (disk == null)
		{
			return false;
		}
		seenSize = now[0];
		seenModified = now[1];
		takeIn(disk);
		return true;
	}

	private void noteSeen()
	{
		long[] s = stat(dir.joinSegment(FILE));
		seenSize = s[0];
		seenModified = s[1];
	}

	private static long[] stat(Filepath file)
	{
		try
		{
			return file.exists() ? new long[]{file.size(), file.getLastModifiedTime().toMillis()} : new long[]{-1, -1};
		}
		catch (IOException e)
		{
			return new long[]{-1, -1};
		}
	}

	/** The cross-process lock, waited for up to {@link #LOCK_WAIT_MS}; null (save anyway) when it can't be had. */
	private static FileLock fileLock(FileChannel ch) throws IOException
	{
		long until = System.currentTimeMillis() + LOCK_WAIT_MS;
		while (true)
		{
			try
			{
				FileLock l = ch.tryLock();
				if (l != null)
				{
					return l;
				}
			}
			catch (OverlappingFileLockException e)
			{
				// held in this JVM by a save of another folder object of the same file: the in-process lock covers it
				return null;
			}
			if (System.currentTimeMillis() >= until)
			{
				log.debug("{} is locked by another client for over {} ms; saving anyway", LOCK_FILE, LOCK_WAIT_MS);
				return null;
			}
			try
			{
				Thread.sleep(20);
			}
			catch (InterruptedException e)
			{
				Thread.currentThread().interrupt();
				return null;
			}
		}
	}
}
