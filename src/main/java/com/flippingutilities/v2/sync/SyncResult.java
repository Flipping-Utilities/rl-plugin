package com.flippingutilities.v2.sync;

import java.util.Collections;
import java.util.List;
import lombok.Value;

/** The server's answer for one pushed record. */
@Value
public class SyncResult
{
	public static final String OK = "ok";
	public static final String MERGED = "merged";
	public static final String UNCHANGED = "unchanged";
	public static final String REJECTED = "rejected";

	/** Lease problems: the record was automatic work and this client may not write it (yet). */
	public static final String LEASE_NOT_HELD = "LEASE_NOT_HELD";
	public static final String PULL_REQUIRED = "PULL_REQUIRED";
	public static final String OVER_ALLOCATED = "OVER_ALLOCATED";
	/** The site holds another version of the record under its id (create-only). */
	public static final String IMMUTABLE = "IMMUTABLE";

	String kind;
	String id;
	String status;
	Long rev;
	/** For rejections: a code, sometimes followed by details ({@code "TAX_MISMATCH expected 24"}). */
	String reason;
	List<String> conflicts;

	public static SyncResult ok(String kind, String id, long rev)
	{
		return new SyncResult(kind, id, OK, rev, null, Collections.emptyList());
	}

	public static SyncResult rejected(String kind, String id, String reason, List<String> conflicts)
	{
		return new SyncResult(kind, id, REJECTED, null, reason, conflicts == null ? Collections.emptyList() : conflicts);
	}

	public boolean isAccepted()
	{
		return !REJECTED.equals(status);
	}

	/** The first word of the reason ({@code TAX_MISMATCH} of {@code "TAX_MISMATCH expected 24"}). */
	public String code()
	{
		if (reason == null)
		{
			return null;
		}
		int space = reason.indexOf(' ');
		return space < 0 ? reason : reason.substring(0, space);
	}

	public boolean isLeaseProblem()
	{
		String c = code();
		return LEASE_NOT_HELD.equals(c) || PULL_REQUIRED.equals(c);
	}
}
