package com.flippingutilities.v2.storage;

import java.util.function.BiPredicate;
import net.runelite.client.util.Filepath;

/** Failures of folder moves and of whole-file writes for tests of other packages (the hooks are package-private there). */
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

	/** The same for whole files too: those have no {@code from} (null), and {@code to} is {@code <folder>/<name>}. */
	public static DirFaults refuseAll(BiPredicate<String, String> refuse)
	{
		DirFaults f = refuse(refuse);
		AtomicFiles.refuse = to -> refuse.test(null, to.getParent().getFileName() + "/" + to.getFileName());
		return f;
	}

	@Override
	public void close()
	{
		AtomicFiles.refuse = null;
		Dirs.refuse = null;
		Dirs.retryMs = retryMs;
	}
}
