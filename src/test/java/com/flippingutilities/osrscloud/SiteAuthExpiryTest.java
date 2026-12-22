package com.flippingutilities.osrscloud;

import com.google.gson.JsonObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class SiteAuthExpiryTest
{
	private static JsonObject claims(Long iat, Long exp)
	{
		JsonObject o = new JsonObject();
		if (iat != null)
		{
			o.addProperty("iat", iat);
		}
		if (exp != null)
		{
			o.addProperty("exp", exp);
		}
		return o;
	}

	@Test
	public void lifetimeCountsFromTheExchangeOnTheLocalClock()
	{
		// the PC clock is an hour behind the site: the token's 15 minutes still count from the exchange
		long site = 1_800_000_000L;
		long local = (site - 3600) * 1000;
		assertEquals(local + 15 * 60_000, SiteAuth.expiresAt(claims(site, site + 900), local));
		// and an hour ahead: not taken for expired at once
		long ahead = (site + 3600) * 1000;
		assertEquals(ahead + 15 * 60_000, SiteAuth.expiresAt(claims(site, site + 900), ahead));
	}

	@Test
	public void withoutIatExpIsUsedAsIsAndWithoutEitherTenMinutes()
	{
		assertEquals(1_800_000_900_000L, SiteAuth.expiresAt(claims(null, 1_800_000_900L), 5));
		assertEquals(1_800_000_900_000L, SiteAuth.expiresAt(claims(1_800_000_900L, 1_800_000_900L), 5));
		assertEquals(5 + 600_000, SiteAuth.expiresAt(claims(null, null), 5));
		assertEquals(5 + 600_000, SiteAuth.expiresAt(null, 5));
	}

	@Test
	public void retryAfterIsKeptOnSiteErrors()
	{
		SiteApiException e = SiteApiException.from(429, "{\"error\":{\"code\":\"RATE_LIMITED\",\"message\":\"slow\"}}",
			new com.google.gson.GsonBuilder().create(), "30");
		assertEquals(30, e.getRetryAfterSeconds());
		assertEquals("RATE_LIMITED", e.getCode());
		assertEquals(true, e.isRetryable());
		assertEquals(0, SiteApiException.from(503, "x", new com.google.gson.GsonBuilder().create(), "Wed, 21 Oct 2026 07:28:00 GMT")
			.getRetryAfterSeconds());
	}
}
