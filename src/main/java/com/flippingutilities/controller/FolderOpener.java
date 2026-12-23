package com.flippingutilities.controller;

import com.flippingutilities.utilities.Safely;
import com.flippingutilities.v2.settings.ProfileOptions;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import net.runelite.client.util.Filepath;

/**
 * Opens a history folder (regular or hardcore) without holding up the game: its options and, the first time, the recipe
 * catalog are read on the plugin's IO thread, and only then is it handed to the client thread, which starts 2.0 over it.
 * That order matters: the first upgrade keeps the parts of the recipes the catalog knows.
 * <p>
 * Opening another folder, or {@link #cancel}, drops the one being read. {@link #open} is called on the client thread.
 */
final class FolderOpener
{
	private final Consumer<Runnable> io;
	private final Consumer<Runnable> client;
	private final Function<Filepath, ProfileOptions> readOptions;
	private final Runnable readCatalog;
	/** Bumped at each open and cancel. */
	private volatile int opening;
	/** The open folder, while its options couldn't be read. */
	private volatile Filepath without;

	FolderOpener(Consumer<Runnable> io, Consumer<Runnable> client, Function<Filepath, ProfileOptions> readOptions, Runnable readCatalog)
	{
		this.io = io;
		this.client = client;
		this.readOptions = readOptions;
		this.readCatalog = readCatalog;
	}

	/** Reads what {@code folder} needs, then runs {@code opened} on the client thread; its options are null when they can't be read. */
	void open(Filepath folder, BiConsumer<Filepath, ProfileOptions> opened)
	{
		int mine = ++opening;
		without = null;
		io.accept(() ->
		{
			ProfileOptions[] options = new ProfileOptions[1];
			Safely.run("reading the profile options", () -> options[0] = readOptions.apply(folder));
			Safely.run("reading the recipe catalog", readCatalog);
			client.accept(() ->
			{
				if (opening == mine)
				{
					without = options[0] == null ? folder : null;
					opened.accept(folder, options[0]);
				}
			});
		});
	}

	/** The open folder's options couldn't be read: tried again. {@code read} runs on the client thread. Io thread. */
	void retryOptions(Consumer<ProfileOptions> read)
	{
		Filepath folder = without;
		int mine = opening;
		if (folder == null)
		{
			return;
		}
		ProfileOptions[] options = new ProfileOptions[1];
		Safely.run("reading the profile options again", () -> options[0] = readOptions.apply(folder));
		if (options[0] != null)
		{
			client.accept(() ->
			{
				if (opening == mine && without == folder)
				{
					without = null;
					read.accept(options[0]);
				}
			});
		}
	}

	/** The plugin was turned off, or the client closes: a folder being read is dropped. Any thread. */
	void cancel()
	{
		opening++;
		without = null;
	}
}
