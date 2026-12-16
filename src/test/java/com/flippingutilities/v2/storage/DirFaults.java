package com.flippingutilities.v2.storage;

import java.util.function.BiPredicate;
import net.runelite.client.util.Filepath;

/** Folder-move failures for tests of other packages (the hook is package-private in {@link Dirs}). */
public final class DirFaults implements AutoCloseable
{
	private final long retryMs = Dirs.retryMs;

	/** Refuses every move {@code refuse} accepts (from, to by file name), retried only briefly. */
	public static DirFaults refuse(BiPredicate<String, String> refuse)
	{
		DirFaults f = new DirFaults();
		Dirs.retryMs = 200;
		Dirs.refuse = (Filepath from, Filepath to) -> refuse.test(from.getFileName(), to.getFileName());
		return f;
	}

	@Override
	public void close()
	{
		Dirs.refuse = null;
		Dirs.retryMs = retryMs;
	}
}
