/*
 * Copyright (c) 2020, Belieal <https://github.com/Belieal>
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package com.flippingutilities.db;

import com.flippingutilities.v2.storage.AtomicFiles;
import com.flippingutilities.v2.storage.Dirs;
import com.flippingutilities.model.*;
import com.flippingutilities.ui.uiutilities.TimeFormatters;
import com.google.gson.Gson;
import com.google.gson.ExclusionStrategy;
import com.google.gson.FieldAttributes;
import com.google.gson.annotations.Expose;
import com.google.gson.stream.JsonWriter;
import com.google.gson.reflect.TypeToken;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;
import org.apache.commons.text.StringEscapeUtils;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.reflect.Type;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

/**
 * This class is responsible for handling all the IO related tasks for persisting trades. This class should contain
 * any logic that pertains to reading/writing to disk. This includes logic related to whether it should reload things
 * again, etc.
 */
@Slf4j
public class TradePersister
{
	/** Gson for deserialization (reads all fields) */
	Gson gson;
	
	/** Gson for serialization (excludes fields with @Expose(serialize=false)) */
	private final Gson writeGson;

	@Getter
	private final Filepath directory;

	private static final String TMP_SUFFIX = ".tmp";
	/** Temporary files of {@link #writeToFile} older than this were left by a crash. */
	private static final long STALE_TMP_MS = 60 * 60_000;

	/** {@code <name>.json.<hex>.tmp}: a temporary file of {@link #writeToFile}. */
	static boolean isOwnTmp(String fileName) {
		if (!fileName.endsWith(TMP_SUFFIX)) {
			return false;
		}
		String stem = fileName.substring(0, fileName.length() - TMP_SUFFIX.length());
		int dot = stem.lastIndexOf('.');
		if (dot < 0 || dot == stem.length() - 1 || !stem.substring(0, dot).endsWith(".json")) {
			return false;
		}
		for (int i = dot + 1; i < stem.length(); i++) {
			if (Character.digit(stem.charAt(i), 16) < 0) {
				return false;
			}
		}
		return true;
	}

	public TradePersister(Gson gson, Filepath directory) {
		this.gson = gson;
		this.directory = directory;
		// Create a Gson for writing that excludes fields marked with @Expose(serialize=false)
		this.writeGson = gson.newBuilder()
			.setExclusionStrategies(new ExclusionStrategy() {
				@Override
				public boolean shouldSkipField(FieldAttributes f) {
					Expose expose = f.getAnnotation(Expose.class);
					return expose != null && !expose.serialize();
				}

				@Override
				public boolean shouldSkipClass(Class<?> clazz) {
					return false;
				}
			})
			.create();
	}

	/**
	 * Creates the plugin data directory and removes the obsolete combined trades file.
	 *
	 * @throws IOException handled in FlippingPlugin
	 */
	public void setupFlippingFolder() throws IOException
	{
		directory.createDirectories();
		long staleBefore = System.currentTimeMillis() - STALE_TMP_MS;
		try (Stream<Filepath> files = Dirs.listing(directory)) {
			Iterator<Filepath> iterator = files.iterator();
			while (iterator.hasNext()) {
				Filepath file = iterator.next();
				if (isOwnTmp(file.getFileName()) && file.isFile() && file.getLastModifiedTime().toMillis() < staleBefore) {
					// left by a write that crashed (a write that failed deletes its own)
					file.deleteIfExists();
					continue;
				}
				if (file.isFile() && file.getFileName().endsWith(".json")) {
					try {
						directory.joinSegment(file.getFileName());
					} catch (IllegalArgumentException e) {
						throw new IOException("Account filename is not supported by RuneLite Filepath: "
							+ file.getFileName() + ". Existing data has not been changed.", e);
					}
				}
			}
		}
		directory.joinSegment("trades.json").deleteIfExists();
	}

	/**
	 * Loads each account's data from the plugin data directory.
	 * Each account's data is stored in separate file in that directory and is named {displayName}.json
	 *
	 * Each account is loaded through loadAccount so backup recovery remains available.
	 *
	 * @return a map of display name to that account's data
	 * @throws IOException handled in FlippingPlugin
	 */
	public Map<String, AccountData> loadAllAccounts() throws IOException
	{
		Map<String, AccountData> accountsData = new HashMap<>();
		try (Stream<Filepath> files = Dirs.listing(directory)) {
			Iterator<Filepath> iterator = files.iterator();
			while (iterator.hasNext()) {
				Filepath file = iterator.next();
				String name = file.getFileName();
				if (!file.isFile() || name.equals("accountwide.json") || !name.endsWith(".json")
					|| name.endsWith(".backup.json") || name.endsWith(".special.json")) {
					continue;
				}
				String displayName = name.substring(0, name.length() - ".json".length());
				accountsData.put(displayName, loadAccount(displayName));
			}
		}

		return accountsData;
	}

	//anything that wants to load an account's data MUST go through this method as it handles various cases such as
	//loading from backups
	public AccountData loadAccount(String displayName)
	{
		log.debug("loading data for {}", displayName);
		try {
			Filepath accountFile = directory.joinSegment(displayName + ".json");
			AccountData accountData = loadFromFile(accountFile);
			if (accountData == null)
			{
				log.warn("data for {} is null for some reason. Will try loading from backup", displayName);
				accountData = loadAccountFromBackup(displayName);
			}
			return accountData;
		}
    catch (OutOfMemoryError e) {
        log.error("OutOfMemoryError while loading data for {}. File may be too large. Returning empty AccountData.", displayName);
        return new AccountData();
    }
    catch (Exception e) {
        log.warn("Got exception {} while loading data for {}. Will try loading from backup", e, displayName);
        return loadAccountFromBackup(displayName);
    }
	}

	private AccountData loadAccountFromBackup(String displayName) {
		log.debug("loading data for {} from backup", displayName);
		try {
			Filepath accountFile = directory.joinSegment(displayName + ".backup.json");
			if (!accountFile.exists()) {
				log.debug("backup for {} does not exist, returning empty AccountData", displayName);
				return new AccountData();
			}
			AccountData accountData = loadFromFile(accountFile);
			if (accountData == null) {
				log.debug("data loaded from backup for {} is null for some reason, returning an empty AccountData object", displayName);
				accountData = new AccountData();
			}
			return accountData;
		}
		catch (Exception e) {
			log.debug("Couldn't load data for {} from backup due to {}", displayName, e);
			return new AccountData();
		}
	}

	private AccountData loadFromFile(Filepath file) throws IOException
	{
		try (BufferedReader bufferedReader = file.openBufferedReader();
			com.google.gson.stream.JsonReader jsonReader = new com.google.gson.stream.JsonReader(bufferedReader))
		{
			return gson.fromJson(jsonReader, AccountData.class);
		}
	}


	public AccountWideData loadAccountWideData() throws IOException {
		Filepath accountFile = directory.joinSegment("accountwide.json");
		if (accountFile.exists()){
			Type type = new TypeToken<AccountWideData>(){}.getType();
			try (BufferedReader reader = accountFile.openBufferedReader()) {
				return gson.fromJson(reader, type);
			}
		}
		else {
			return new AccountWideData();
		}
	}

	/**
	 * Reads a small json file of this directory (such as the osrs.cloud session or sync cursor).
	 *
	 * @param name file name without ".json"
	 * @return the parsed value, or null if the file doesn't exist or can't be read
	 */
	public <T> T readSpecial(String name, Class<T> type) {
		try {
			Filepath file = directory.joinSegment(name + ".json");
			if (!file.exists()) {
				return null;
			}
			try (BufferedReader reader = file.openBufferedReader()) {
				return gson.fromJson(reader, type);
			}
		}
		catch (Exception e) {
			log.warn("couldn't read {}", name, e);
			return null;
		}
	}

	public BackupCheckpoints fetchBackupCheckpoints() {
		try {
			log.debug("Fetching backup checkpoints");
			Filepath backupCheckpointsFile = directory.joinSegment("backupcheckpoints.special.json");
			if (backupCheckpointsFile.exists()){
				Type type = new TypeToken<BackupCheckpoints>(){}.getType();
				try (BufferedReader reader = backupCheckpointsFile.openBufferedReader()) {
					return gson.fromJson(reader, type);
				}
			}
			else {
				return new BackupCheckpoints();
			}
		}
		catch (Exception e) {
			return new BackupCheckpoints();
		}
	}

	/**
	 * Stores trades in the plugin data directory as {account's display name}.json: a temporary file, flushed to disk, then
	 * an atomic replace, so a crash or a power loss leaves the old file or the new one. The temporary file never stays
	 * behind after a failure.
	 *
	 * @param displayName display name of the account the data is associated with
	 * @param data        the trades and last offers of that account
	 * @throws IOException
	 */
	public void writeToFile(String displayName, Object data) throws IOException {
		log.debug("Writing to file for {}", displayName);
		writeAtomically(displayName, channel -> {
			// not closed here: closing the stream would close the channel before it is flushed to disk
			Writer writer = new BufferedWriter(new OutputStreamWriter(Channels.newOutputStream(channel), StandardCharsets.UTF_8));
			JsonWriter jsonWriter = new JsonWriter(writer);
			writeGson.toJson(data, data.getClass(), jsonWriter);
			jsonWriter.flush();
		});
	}

	/**
	 * A copy of {@code data} holding exactly what {@link #writeToFile} writes of it (written to json and read back). For
	 * the small parts of an account that have no faithful copy method; taken on the thread that owns the data, written
	 * later on another thread.
	 */
	public <T> T copyViaJson(T data, Type type) {
		return data == null ? null : writeGson.fromJson(writeGson.toJsonTree(data, type), type);
	}

	private interface ChannelWrite {
		void write(FileChannel channel) throws IOException;
	}

	private void writeAtomically(String displayName, ChannelWrite body) throws IOException {
		Filepath accountFile = directory.joinSegment(displayName + ".json");
		// a name of its own per write: two writers of one file (2.0's dual-write and a 1.x save, or another client)
		// never write into, rename or delete each other's temporary file
		Filepath tempFile = directory.joinSegment(displayName + ".json." + Long.toHexString(
			ThreadLocalRandom.current().nextLong() & Long.MAX_VALUE) + TMP_SUFFIX);
		boolean replaced = false;
		try {
			try (FileChannel channel = tempFile.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
				StandardOpenOption.TRUNCATE_EXISTING)) {
				body.write(channel);
				channel.force(true);
			}
			AtomicFiles.replace(tempFile, accountFile);
			replaced = true;
		} finally {
			// any failure (a full disk, a serialization error, a race with the client thread) leaves no temporary file
			if (!replaced) {
				try {
					tempFile.deleteIfExists();
				} catch (IOException e) {
					log.debug("couldn't delete {}", tempFile.getFileName(), e);
				}
			}
		}
	}

	/**
	 * Opens an account's file as written, for exports that must keep it byte for byte (the anonymised history
	 * export). Callers close the reader.
	 */
	public java.io.Reader openRaw(String displayName) throws IOException
	{
		return directory.joinSegment(displayName + ".json").openBufferedReader();
	}

	/**
	 * True when two file names in {@code dir} name the same file: equal, or equal ignoring case on a case-insensitive
	 * file system (Windows, macOS), where {@code main man.json} and {@code Main Man.json} are one file (review M10). The
	 * directory listing tells the two cases apart: a case-sensitive file system lists both names.
	 */
	public static boolean sameFile(Filepath dir, String a, String b) throws IOException
	{
		if (a.equals(b))
		{
			return true;
		}
		if (!a.equalsIgnoreCase(b) || !dir.joinSegment(a).exists() || !dir.joinSegment(b).exists())
		{
			return false;
		}
		boolean[] listed = new boolean[2];
		try (Stream<Filepath> files = Dirs.listing(dir))
		{
			files.forEach(f ->
			{
				listed[0] |= f.getFileName().equals(a);
				listed[1] |= f.getFileName().equals(b);
			});
		}
		return !(listed[0] && listed[1]);
	}

	/** {@link #sameFile(Filepath, String, String)} in this persister's folder. */
	public boolean sameFile(String a, String b) throws IOException
	{
		return sameFile(directory, a, b);
	}

	public void deleteFile(String fileName)
	{
		try {
			directory.joinSegment(fileName).deleteIfExists();
			log.debug("{} deleted", fileName);
		} catch (IOException e) {
			log.debug("unable to delete {}", fileName, e);
		}
	}

	/**
	 * Creates a pre-migration backup file for an account before migration.
	 * This should only be called when migration is actually needed.
	 */
	public void createPreMigrationBackup(String displayName) throws IOException {
		Filepath accountFile = directory.joinSegment(displayName + ".json");
		Filepath backupFile = directory.joinSegment(displayName + ".json.pre-migration");
		if (!backupFile.exists() && accountFile.exists()) {
			accountFile.copyTo(backupFile);
			log.info("Created pre-migration backup: {}", backupFile.getFileName());
		}
	}

	/**
	 * Deletes the pre-migration backup file for an account after successful migration.
	 * This should be called after the account data has been successfully saved in the new format.
	 */
	public void deletePreMigrationBackup(String displayName) {
		String backupFileName = displayName + ".json.pre-migration";
		try {
			directory.joinSegment(backupFileName).deleteIfExists();
			log.info("Deleted pre-migration backup: {}", backupFileName);
		} catch (IOException e) {
			log.warn("Failed to delete pre-migration backup: {}", backupFileName, e);
		}
	}


	public static void exportToCsv(Filepath file, List<FlippingItem> trades, String startOfIntervalName) throws IOException {
		try (BufferedWriter out = file.openBufferedWriter()) {
			String comment = "Displaying trades for selected time interval: " + startOfIntervalName;
			out.write("# " + comment.replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\r\n# ") + "\r\n");
			writeCsvRecord(out, "name", "date", "quantity", "price", "state");

			for (FlippingItem item : trades) {
				for (OfferEvent offer : item.getHistory().getCompressedOfferEvents()) {
					writeCsvRecord(out,
							item.getItemName(),
							TimeFormatters.formatInstantToDate(offer.getTime()),
							offer.getCurrentQuantityInTrade(),
							offer.getPrice(),
							offer.getState()
					);
				}
				out.write(String.format("# Total profit: %d\r\n\r\n",
					FlippingItem.getProfit(item.getHistory().getCompressedOfferEvents())));
			}
		}
	}

	private static void writeCsvRecord(BufferedWriter out, Object... fields) throws IOException {
		for (int i = 0; i < fields.length; i++) {
			if (i > 0) {
				out.write(',');
			}
			if (fields[i] == null) {
				continue;
			}
			String value = fields[i].toString();
			String escaped = StringEscapeUtils.escapeCsv(value);
			// Retain Commons CSV's additional quoting for empty first fields, whitespace,
			// and first fields starting with a non-ASCII-alphanumeric character.
			boolean quote = value.isEmpty() && i == 0;
			if (!value.isEmpty()) {
				char first = value.charAt(0);
				boolean startsWithLetterOrDigit = (first >= '0' && first <= '9')
					|| (first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z');
				quote = first <= '#' || value.charAt(value.length() - 1) <= ' '
					|| (i == 0 && !startsWithLetterOrDigit);
			}
			if (quote && escaped.equals(value)) {
				escaped = '"' + escaped + '"';
			}
			out.write(escaped);
		}
		out.write("\r\n");
	}
}
