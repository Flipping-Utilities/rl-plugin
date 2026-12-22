package com.flippingutilities.osrscloud;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * osrs.cloud login state: the device login that yields a better-auth session token (stored account-wide), and the
 * short-lived Convex JWT exchanged from it. The JWT is cached and refreshed when it has less than two minutes left.
 * A 401 on a call triggers one re-exchange; a 401 on the exchange itself means the session is gone and the user is
 * logged out. Ported from the WIP DiscordOauthHandler.
 */
@Slf4j
public class SiteAuth
{
	public interface SessionStore
	{
		SiteSession load();

		void save(SiteSession session);
	}

	@FunctionalInterface
	public interface AuthedCall<T>
	{
		T call(String jwt) throws IOException, SiteApiException;
	}

	public static class NotLoggedInException extends Exception
	{
		NotLoggedInException()
		{
			super("not logged in to osrs.cloud");
		}
	}

	static final long REFRESH_MARGIN_MS = 120_000;
	private static final int DEFAULT_POLL_SECONDS = 5;

	private final SiteApi api;
	private final SessionStore store;
	private final LongSupplier clock;
	private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
	private SiteSession session;
	/** Held while refreshing the JWT (network I/O), separately from this object's monitor which the UI uses. */
	private final Object jwtLock = new Object();
	private volatile String jwt;
	private volatile long jwtExpiresAt;
	private volatile String lastLogoutReason;
	private ScheduledFuture<?> pendingPoll;
	private CompletableFuture<Void> pendingLogin;

	public SiteAuth(SiteApi api, SessionStore store, LongSupplier clock)
	{
		this.api = api;
		this.store = store;
		this.clock = clock;
		SiteSession loaded = store.load();
		this.session = loaded == null ? new SiteSession() : loaded;
	}

	public void addListener(Runnable listener)
	{
		listeners.add(listener);
	}

	private void notifyListeners()
	{
		listeners.forEach(l -> {
			try
			{
				l.run();
			}
			catch (RuntimeException e)
			{
				log.warn("osrs.cloud login listener failed", e);
			}
		});
	}

	public synchronized boolean isLoggedIn()
	{
		return session.isLoggedIn();
	}

	public synchronized SiteSession getSession()
	{
		return session;
	}

	public synchronized void updateSession(Consumer<SiteSession> change)
	{
		change.accept(session);
		store.save(session);
	}

	public String getLastLogoutReason()
	{
		return lastLogoutReason;
	}

	/**
	 * @return a Convex JWT valid for at least two more minutes. Blocks on the network when it has to refresh.
	 */
	public String getJwt() throws IOException, SiteApiException, NotLoggedInException
	{
		synchronized (jwtLock)
		{
			String sessionToken;
			synchronized (this)
			{
				if (!session.isLoggedIn())
				{
					throw new NotLoggedInException();
				}
				sessionToken = session.getSessionToken();
			}
			String current = jwt;
			if (current != null && jwtExpiresAt - clock.getAsLong() > REFRESH_MARGIN_MS)
			{
				return current;
			}
			return exchange(sessionToken);
		}
	}

	private String exchange(String sessionToken) throws IOException, SiteApiException, NotLoggedInException
	{
		String token;
		// taken before the request: the token's lifetime counts from at most this moment
		long askedAt = clock.getAsLong();
		try
		{
			token = api.fetchConvexToken(sessionToken);
		}
		catch (SiteApiException e)
		{
			if (e.isUnauthorized())
			{
				logout("Your osrs.cloud session expired, please log in again");
				throw new NotLoggedInException();
			}
			throw e;
		}
		JsonObject claims = claimsOf(token);
		String sub = claims != null && claims.has("sub") ? claims.get("sub").getAsString() : null;
		String name = claims != null && claims.has("name") && !claims.get("name").isJsonNull() ? claims.get("name").getAsString() : null;
		boolean changed = false;
		synchronized (this)
		{
			if (!sessionToken.equals(session.getSessionToken()))
			{
				//logged out (or in again) while exchanging
				throw new NotLoggedInException();
			}
			jwt = token;
			jwtExpiresAt = expiresAt(claims, askedAt);
			if (sub != null && (!sub.equals(session.getUserId()) || (name != null && !name.equals(session.getUserName()))))
			{
				session.setUserId(sub);
				if (name != null)
				{
					session.setUserName(name);
				}
				store.save(session);
				changed = true;
			}
		}
		if (changed)
		{
			notifyListeners();
		}
		return token;
	}

	public void invalidateJwt()
	{
		jwt = null;
		jwtExpiresAt = 0;
	}

	/**
	 * Runs an authenticated call; on a 401 the JWT is exchanged again and the call retried once. A second 401 logs out.
	 */
	public <T> T withJwt(AuthedCall<T> call) throws IOException, SiteApiException, NotLoggedInException
	{
		try
		{
			return call.call(getJwt());
		}
		catch (SiteApiException e)
		{
			if (!e.isUnauthorized())
			{
				throw e;
			}
			invalidateJwt();
		}
		try
		{
			return call.call(getJwt());
		}
		catch (SiteApiException e)
		{
			if (e.isUnauthorized())
			{
				logout("osrs.cloud rejected the session, please log in again");
				throw new NotLoggedInException();
			}
			throw e;
		}
	}

	public String getUserId() throws IOException, SiteApiException, NotLoggedInException
	{
		getJwt();
		synchronized (this)
		{
			if (session.getUserId() == null)
			{
				throw new SiteApiException(500, "NO_USER", "the convex token has no subject");
			}
			return session.getUserId();
		}
	}

	public void logout(String reason)
	{
		synchronized (this)
		{
			if (!session.isLoggedIn())
			{
				return;
			}
			log.info("logging out of osrs.cloud: {}", reason);
			lastLogoutReason = reason;
			session.setSessionToken(null);
			session.setUserId(null);
			session.setUserName(null);
			jwt = null;
			jwtExpiresAt = 0;
			store.save(session);
		}
		notifyListeners();
	}

	// ------------------------------------------------------------------ device login

	/**
	 * Starts the device login on the given executor. onCode receives the code to show (and the url to open);
	 * the future completes once the user approved it on the site and the session is stored.
	 */
	public synchronized CompletableFuture<Void> startDeviceLogin(ScheduledExecutorService executor, Consumer<SiteApi.DeviceCode> onCode)
	{
		cancelDeviceLogin();
		CompletableFuture<Void> future = new CompletableFuture<>();
		pendingLogin = future;
		executor.execute(() -> {
			try
			{
				SiteApi.DeviceCode code = api.requestDeviceCode();
				if (code == null || code.getDevice_code() == null || code.getUser_code() == null)
				{
					future.completeExceptionally(new IllegalStateException("osrs.cloud did not return a login code"));
					return;
				}
				onCode.accept(code);
				long deadline = clock.getAsLong() + (code.getExpires_in() > 0 ? code.getExpires_in() : 1800) * 1000L;
				int interval = code.getInterval() > 0 ? code.getInterval() : DEFAULT_POLL_SECONDS;
				schedulePoll(executor, code.getDevice_code(), future, interval, deadline);
			}
			catch (Exception e)
			{
				future.completeExceptionally(e);
			}
		});
		return future;
	}

	public synchronized void cancelDeviceLogin()
	{
		if (pendingPoll != null)
		{
			pendingPoll.cancel(false);
			pendingPoll = null;
		}
		if (pendingLogin != null && !pendingLogin.isDone())
		{
			pendingLogin.cancel(false);
		}
		pendingLogin = null;
	}

	private synchronized void schedulePoll(ScheduledExecutorService executor, String deviceCode, CompletableFuture<Void> future,
										   int interval, long deadline)
	{
		if (future.isDone())
		{
			return;
		}
		pendingPoll = executor.schedule(() -> poll(executor, deviceCode, future, interval, deadline), interval, TimeUnit.SECONDS);
	}

	private void poll(ScheduledExecutorService executor, String deviceCode, CompletableFuture<Void> future, int interval, long deadline)
	{
		if (future.isDone())
		{
			return;
		}
		if (clock.getAsLong() > deadline)
		{
			future.completeExceptionally(new IllegalStateException("The login code expired, please try again"));
			return;
		}
		int next = interval;
		try
		{
			SiteApi.DeviceToken token = api.pollDeviceToken(deviceCode);
			if (token.getAccess_token() != null && !token.getAccess_token().isEmpty())
			{
				synchronized (this)
				{
					session.setSessionToken(token.getAccess_token());
					session.setUserId(null);
					session.setUserName(null);
					invalidateJwt();
					store.save(session);
				}
				lastLogoutReason = null;
				try
				{
					getJwt();
				}
				catch (Exception e)
				{
					//the session is stored; the exchange is retried by the next sync
					log.warn("couldn't get a convex token right after logging in", e);
				}
				notifyListeners();
				future.complete(null);
				return;
			}
			String error = token.getError();
			if ("slow_down".equals(error))
			{
				next = interval + 5;
			}
			else if ("expired_token".equals(error))
			{
				future.completeExceptionally(new IllegalStateException("The login code expired, please try again"));
				return;
			}
			else if ("access_denied".equals(error))
			{
				future.completeExceptionally(new IllegalStateException("The login was denied"));
				return;
			}
			else if (!"authorization_pending".equals(error))
			{
				future.completeExceptionally(new IllegalStateException(
					token.getError_description() != null ? token.getError_description() : error));
				return;
			}
		}
		catch (IOException | SiteApiException e)
		{
			log.debug("device login poll failed, retrying", e);
		}
		schedulePoll(executor, deviceCode, future, next, deadline);
	}

	/**
	 * When a token exchanged at {@code askedAt} (local clock) stops being valid, in local time. With {@code iat} its
	 * lifetime ({@code exp - iat}) counts from the exchange, so a PC clock minutes off neither keeps an expired token
	 * (401s until the next exchange) nor exchanges on every call. Without {@code iat}, {@code exp} as is; without
	 * either, ten minutes.
	 */
	static long expiresAt(JsonObject claims, long askedAt)
	{
		try
		{
			if (claims != null && claims.has("exp") && !claims.get("exp").isJsonNull())
			{
				long exp = claims.get("exp").getAsLong();
				if (claims.has("iat") && !claims.get("iat").isJsonNull())
				{
					long iat = claims.get("iat").getAsLong();
					if (exp > iat)
					{
						return askedAt + (exp - iat) * 1000;
					}
				}
				return exp * 1000;
			}
		}
		catch (RuntimeException e)
		{
			log.debug("unreadable exp/iat in the convex token", e);
		}
		return askedAt + 10 * 60_000;
	}

	/**
	 * Decodes the claims of a JWT without verifying it (the server verifies it; the plugin only reads exp/sub).
	 */
	static JsonObject claimsOf(String token)
	{
		try
		{
			String[] parts = token.split("\\.");
			String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
			// JsonParser, not a fresh Gson: the Plugin Hub packager rejects `new Gson()` (inject the client's instead)
			return new JsonParser().parse(payload).getAsJsonObject();
		}
		catch (RuntimeException e)
		{
			log.debug("couldn't read the claims of the convex token", e);
			return null;
		}
	}
}
