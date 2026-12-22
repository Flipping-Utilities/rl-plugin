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
import com.google.gson.Gson;
import com.google.gson.ExclusionStrategy;
import com.google.gson.FieldAttributes;
import com.google.gson.annotations.Expose;
import com.google.gson.stream.JsonWriter;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

/** Writes a 1.x account file, the way 1.x does (the "write my 2.0 trades into the 1.x file" escape hatch). */
@Slf4j
public class TradePersister
{
	/** Gson for serialization (excludes fields with @Expose(serialize=false)) */
	private final Gson writeGson;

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

	/** Removes what a crash left of {@link #writeToFile} in {@code dir} (a write that failed deletes its own). */
	public static void removeStaleTmp(Filepath dir) throws IOException {
		long before = System.currentTimeMillis() - STALE_TMP_MS;
		List<Filepath> stale = new ArrayList<>();
		try (Stream<Filepath> files = Dirs.listing(dir)) {
			Iterator<Filepath> it = files.iterator();
			while (it.hasNext()) {
				Filepath f = it.next();
				if (isOwnTmp(f.getFileName()) && f.isFile() && f.getLastModifiedTime().toMillis() < before) {
					stale.add(f);
				}
			}
		}
		for (Filepath f : stale) {
			f.deleteIfExists();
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

	private interface ChannelWrite {
		void write(FileChannel channel) throws IOException;
	}

	private void writeAtomically(String displayName, ChannelWrite body) throws IOException {
		Filepath accountFile = directory.joinSegment(displayName + ".json");
		// a name of its own per write: two writers of one file (another client)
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
}
