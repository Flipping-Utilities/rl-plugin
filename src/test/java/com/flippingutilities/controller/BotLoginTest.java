package com.flippingutilities.controller;

import com.flippingutilities.v2.settings.ProfileOptions;
import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import net.runelite.client.util.Filepath;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/** The Flopper bot's older login, against an api whose answer the test holds. */
public class BotLoginTest
{
	private final CountDownLatch asked = new CountDownLatch(1);
	private final CountDownLatch answer = new CountDownLatch(1);
	private volatile int status = 200;
	private volatile String body;

	private ProfileOptions options;
	private ApiAuthHandler login;
	private ApiRequestHandler api;

	@Before
	public void setUp() throws Exception
	{
		options = ProfileOptions.load(Filepath.Unchecked.getRooted(Files.createTempDirectory("bot-login")), new Gson(), Runnable::run);
		FlippingPlugin plugin = new FlippingPlugin()
		{
			@Override
			public ProfileOptions getProfileOptions()
			{
				return options;
			}

			@Override
			public ApiAuthHandler getApiAuthHandler()
			{
				return login;
			}

			@Override
			public ApiRequestHandler getApiRequestHandler()
			{
				return api;
			}

			@Override
			public OkHttpClient getHttpClient()
			{
				return new OkHttpClient.Builder().addInterceptor(chain ->
				{
					asked.countDown();
					try
					{
						answer.await(20, TimeUnit.SECONDS);
					}
					catch (InterruptedException e)
					{
						throw new IOException(e);
					}
					return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("")
						.body(ResponseBody.create(MediaType.parse("application/json"), body)).build();
				}).build();
			}
		};
		plugin.gson = new Gson();
		login = new ApiAuthHandler(plugin);
		api = new ApiRequestHandler(plugin);
	}

	/** Valid for two more days: it is refreshed at the start. */
	private static String nearlyRunOut()
	{
		Base64.Encoder e = Base64.getUrlEncoder().withoutPadding();
		return e.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "." + e.encodeToString(
			("{\"exp\":" + (System.currentTimeMillis() / 1000 + 2 * 24 * 3600) + "}").getBytes(StandardCharsets.UTF_8)) + ".sig";
	}

	private CompletableFuture<String> refreshing() throws Exception
	{
		options.put(ProfileOptions.JWT, nearlyRunOut());
		CompletableFuture<String> f = login.checkExistingJwt();
		assertTrue(asked.await(20, TimeUnit.SECONDS));
		return f;
	}

	@Test
	public void aSignOutWhileItIsRefreshedStays() throws Exception
	{
		body = "{\"data\":{\"access_token\":\"new-one\"},\"errors\":[]}";
		CompletableFuture<String> refresh = refreshing();
		login.signOut();
		answer.countDown();
		refresh.get(20, TimeUnit.SECONDS);
		assertNull(login.jwt());
		assertFalse(login.isHasValidJWT());
	}

	@Test
	public void aRefreshedLoginIsKept() throws Exception
	{
		body = "{\"data\":{\"access_token\":\"new-one\"},\"errors\":[]}";
		answer.countDown();
		refreshing().get(20, TimeUnit.SECONDS);
		assertEquals("new-one", login.jwt());
		assertTrue(login.isHasValidJWT());
		assertFalse(login.isTroubled());
	}

	/** The page says "It is tried again by itself": the login that is still good goes on being used. */
	@Test
	public void aRefreshThatFailsKeepsTheLoginInUse() throws Exception
	{
		status = 503;
		body = "{}";
		answer.countDown();
		CompletableFuture<String> refresh = refreshing();
		refresh.get(20, TimeUnit.SECONDS);
		assertTrue(login.isHasValidJWT());
		assertTrue(login.isTroubled());
		login.worked();
		assertFalse(login.isTroubled());
	}

	/** "Checking your token…" must end, and what the answer holds stays out of the log. */
	@Test
	public void anAnswerThatIsNoJsonFailsTheSignIn() throws Exception
	{
		body = "<html>one-time-secret</html>";
		answer.countDown();
		try
		{
			login.loginWithToken("one-time").get(20, TimeUnit.SECONDS);
			fail("signed in");
		}
		catch (ExecutionException e)
		{
			assertFalse(String.valueOf(e.getCause()), String.valueOf(e.getCause()).contains("secret"));
		}
		assertFalse(login.isHasValidJWT());
	}
}
