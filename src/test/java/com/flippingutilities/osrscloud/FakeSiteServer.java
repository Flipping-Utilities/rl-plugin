package com.flippingutilities.osrscloud;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * An in-memory osrs.cloud for tests, plugged into OkHttp as an interceptor so no socket is ever opened: the device login,
 * the token exchange, and the live slot pushes (recorded). Sync v2 has its own fake ({@code FakeSyncServer}).
 */
public class FakeSiteServer implements Interceptor
{
	public static final String SITE = "https://site.test";
	private static final MediaType JSON = MediaType.parse("application/json");

	private final Gson gson = new Gson();
	public final List<String> requests = new CopyOnWriteArrayList<>();
	public final List<JsonObject> slotPushes = new CopyOnWriteArrayList<>();

	public String userId = "user-1";
	public String validSession = "session-1";
	public int pendingPolls = 1;
	public long now = 1_767_225_600_000L;
	public int tokenExchanges;
	/** No request gets through. */
	public boolean offline;
	/** Every request is answered with this status; 0: normally. */
	public int broken;
	/** What the sign-in page answers instead of "not yet"; null: normally. */
	public String deviceError;
	public int codeSeconds = 600;
	/** Thrown when a sign-in asks whether it was approved. */
	public Error failPolls;
	public boolean slotsFail;

	public OkHttpClient client()
	{
		return new OkHttpClient.Builder().addInterceptor(this).build();
	}

	public static String jwt(String sub, long expEpochSeconds)
	{
		Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
		String header = enc.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
		String payload = enc.encodeToString(("{\"sub\":\"" + sub + "\",\"name\":\"Tester\",\"exp\":" + expEpochSeconds + "}")
			.getBytes(StandardCharsets.UTF_8));
		return header + "." + payload + ".sig";
	}

	@Override
	public synchronized Response intercept(Chain chain) throws IOException
	{
		Request request = chain.request();
		String path = request.url().encodedPath();
		String body = bodyOf(request);
		requests.add(request.method() + " " + path);

		if (offline)
		{
			throw new IOException("no connection");
		}
		if (broken != 0)
		{
			return respond(request, broken, "{}");
		}
		switch (request.method() + " " + path)
		{
			case "POST /api/auth/device/code":
				return respond(request, 200, "{\"device_code\":\"dev-1\",\"user_code\":\"ABCD-1234\",\"verification_uri\":\""
					+ SITE + "/plugin-login\",\"verification_uri_complete\":\"" + SITE + "/plugin-login?code=ABCD-1234\","
					+ "\"expires_in\":" + codeSeconds + ",\"interval\":1}");
			case "POST /api/auth/device/token":
				if (failPolls != null)
				{
					throw failPolls;
				}
				if (deviceError != null)
				{
					return respond(request, 400, "{\"error\":\"" + deviceError + "\"}");
				}
				if (pendingPolls-- > 0)
				{
					return respond(request, 400, "{\"error\":\"authorization_pending\",\"error_description\":\"pending\"}");
				}
				return respond(request, 200, "{\"access_token\":\"" + validSession + "\",\"token_type\":\"Bearer\",\"expires_in\":604800}");
			case "GET /api/auth/convex/token":
				if (!("Bearer " + validSession).equals(request.header("Authorization")))
				{
					return respond(request, 401, "{\"code\":\"UNAUTHORIZED\",\"message\":\"no session\"}");
				}
				tokenExchanges++;
				return respond(request, 200, "{\"token\":\"" + jwt(userId, now / 1000 + 900) + "\"}");
			case "POST /api/sync/v1/slots":
				if (!authorized(request))
				{
					return respond(request, 401, "{\"error\":{\"code\":\"UNAUTHORIZED\",\"message\":\"no token\"}}");
				}
				if (slotsFail)
				{
					return respond(request, 500, "{\"error\":{\"code\":\"INTERNAL\",\"message\":\"down\"}}");
				}
				slotPushes.add(gson.fromJson(body, JsonObject.class));
				return respond(request, 200, "{\"accountUuid\":\"a\",\"changed\":8}");
			default:
				break;
		}
		return respond(request, 404, "{}");
	}

	private boolean authorized(Request request)
	{
		String header = request.header("Authorization");
		if (header == null || !header.startsWith("Bearer "))
		{
			return false;
		}
		JsonObject claims = SiteAuth.claimsOf(header.substring(7));
		return claims != null && userId.equals(claims.get("sub").getAsString())
			&& claims.get("exp").getAsLong() * 1000 > now;
	}

	private static Response respond(Request request, int status, String json)
	{
		return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fake")
			.body(ResponseBody.create(JSON, json)).build();
	}

	private static String bodyOf(Request request) throws IOException
	{
		if (request.body() == null)
		{
			return "";
		}
		Buffer buffer = new Buffer();
		request.body().writeTo(buffer);
		return buffer.readUtf8();
	}
}
