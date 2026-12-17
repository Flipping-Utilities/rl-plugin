package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.Schema;
import java.util.function.LongSupplier;
import lombok.Builder;
import lombok.Value;

/** Tunables of an {@link AccountStore}. Defaults suit the plugin; tests inject a clock. */
@Value
@Builder(toBuilder = true)
public class StoreOptions
{
	/** Wall clock in epoch ms. */
	@Builder.Default
	LongSupplier clock = System::currentTimeMillis;
	/** Plugin version written in journal headers. */
	@Builder.Default
	String app = "2.0.0";
	/** fsync every append batch (~1 ms on NVMe). */
	@Builder.Default
	boolean fsync = true;
	/** A month is sealed once this long has passed after its end (late appends from skewed clocks land before). */
	@Builder.Default
	long sealGraceMs = 24L * 3600_000L;
	/** Validate records with RecordValidator on read (skip and count invalid ones). */
	@Builder.Default
	boolean validateOnRead = true;

	/** Schema version this build writes; files of a higher one open read-only (tests simulate an older build). */
	@Builder.Default
	int schema = Schema.VERSION;

	public static StoreOptions defaults()
	{
		return builder().build();
	}

	public long now()
	{
		return clock.getAsLong();
	}

	/** True when this build may append to a file written with schema {@code version}. */
	public boolean canWrite(int version)
	{
		return version <= schema;
	}
}
