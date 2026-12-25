package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.storage.DirFaults;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** Every folder move and every whole-file write of an operation: one of them fails, or the client dies before each. */
final class Steps
{
	/** The step that failed, null: there are fewer. */
	String failed;
	/** What the client would leave that dies before each step. */
	final List<Path> left = new ArrayList<>();
	final List<String> names = new ArrayList<>();

	private final int which;
	private final boolean forGood;
	private final Supplier<Path> copy;
	private String last;

	private boolean dies;

	private Steps(int which, boolean forGood, Supplier<Path> copy)
	{
		this.which = which;
		this.forGood = forGood;
		this.copy = copy;
	}

	/** @param forGood what failed once fails until the operation is over: a program holds that file, or the disk is full */
	static Steps fail(int which, boolean forGood)
	{
		return new Steps(which, forGood, null);
	}

	static Steps copies(Supplier<Path> copy)
	{
		return new Steps(-1, false, copy);
	}

	/** Nothing fails, {@code copy} is made before one step ({@link #failed} tells which). */
	static Steps copyAt(int which, Supplier<Path> copy)
	{
		Steps s = new Steps(which, false, copy);
		s.dies = true;
		return s;
	}

	DirFaults on()
	{
		return DirFaults.refuseAll(this::refuse);
	}

	private synchronized boolean refuse(String from, String to)
	{
		String step = (from == null ? "writes " + to : from + " -> " + to).replaceAll("\\d{13}", "T").replaceAll("\\.[0-9a-f]{8,16}\\.tmp", ".tmp");
		boolean triedAgain = !dies && from != null && step.equals(failed) && step.equals(last);
		last = step;
		if (triedAgain || !dies && forGood && step.equals(failed))
		{
			return true;
		}
		if (copy != null && (!dies || names.size() == which))
		{
			left.add(copy.get());
		}
		names.add(step);
		if (names.size() - 1 == which)
		{
			failed = step;
			return !dies;
		}
		return false;
	}
}
