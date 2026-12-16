package com.flippingutilities.v2.model;

/**
 * Schema versioning (docs/v2/records.md, "Schema version and upgrades").
 * <ul>
 *     <li>Additive changes (new optional keys, new record kinds, new enum values) keep the version: readers ignore
 *     what they don't know and write unknown keys of a record back unchanged.</li>
 *     <li>A breaking change bumps {@link #VERSION}. A newer reader upgrades older lines on read; files are only
 *     rewritten when a sealed month is compacted. A reader never appends to a file, nor writes account.json,
 *     whose version is higher than its own.</li>
 * </ul>
 */
public final class Schema
{
	/**
	 * 2: recipe tree co-products ({@code co}, {@code w}, review M22) and explicit-lot recipe leaves (a leaf whose legs
	 * are lots of its own item takes only its units from them). Version 1 builds drop the tree keys they don't know,
	 * so they must open these accounts read-only (records.md §13, §20).
	 */
	public static final int VERSION = 2;

	private Schema()
	{
	}

	/** True when this build may append to a file written with schema {@code version}. */
	public static boolean canWrite(int version)
	{
		return version <= VERSION;
	}
}
