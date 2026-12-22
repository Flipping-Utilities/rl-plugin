package com.flippingutilities.v2.selfcheck;

import com.flippingutilities.v2.settings.BuildInfo;
import com.flippingutilities.v2.settings.BuildInfoAccess;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import net.runelite.client.util.Filepath;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class SelfCheckTest
{
	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	private final List<Request> requests = new ArrayList<>();
	private final List<String> bodies = new ArrayList<>();
	private int status = 204;
	private final AtomicLong clock = new AtomicLong(1_800_000_000_000L);
	private SelfCheckMode mode = SelfCheckMode.BETA_ONLY;
	private ScheduledExecutorService executor;

	@Before
	public void setUp()
	{
		executor = Executors.newSingleThreadScheduledExecutor();
	}

	@After
	public void tearDown()
	{
		executor.shutdownNow();
	}

	private OkHttpClient fakeHttp()
	{
		return new OkHttpClient.Builder().addInterceptor(chain -> {
			Request r = chain.request();
			requests.add(r);
			Buffer b = new Buffer();
			r.body().writeTo(b);
			bodies.add(b.readString(StandardCharsets.UTF_8));
			return new Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(status).message("x")
				.body(ResponseBody.create(MediaType.parse("application/json"), "")).build();
		}).build();
	}

	private SelfCheckReporter reporter(BuildInfo build, SelfCheckMetrics metrics, StorageCounters storage, File dir)
	{
		SelfCheckReporter.Host host = new SelfCheckReporter.Host()
		{
			@Override
			public SelfCheckMode mode()
			{
				return mode;
			}

			@Override
			public String siteUrl()
			{
				return "https://beta.osrs.cloud/";
			}

			@Override
			public String game()
			{
				return "osrs";
			}

			@Override
			public int accountCount()
			{
				return 3;
			}

			@Override
			public String runeliteVersion()
			{
				return "1.11.20";
			}
		};
		return new SelfCheckReporter(host, fakeHttp(), executor, metrics, storage, SelfCheckState.load(Filepath.Unchecked.getRooted(dir.toPath())), build, clock::get);
	}

	private static final BuildInfo BETA = new BuildInfo("2.0.0-beta.3", BuildInfo.Channel.BETA);
	private static final BuildInfo RELEASE = new BuildInfo("2.0.0", BuildInfo.Channel.RELEASE);

	@Test
	public void reportMatchesTheSiteSchema() throws Exception
	{
		SelfCheckMetrics metrics = new SelfCheckMetrics();
		metrics.invariants("lots_balance", 120, 0);
		metrics.invariant("fills_monotonic", false);
		for (int i = 1; i <= 100; i++)
		{
			metrics.timing(SelfCheckMetrics.LEDGER_LOAD, i);
		}
		metrics.timing(SelfCheckMetrics.STORE_SAVE, 3.14159);
		SelfCheckReporter r = reporter(BETA, metrics, () -> new StorageCounters.Snapshot(2, 1, 0, 123456), tmp.getRoot());

		JsonObject report = r.buildReport(new StorageCounters.Snapshot(2, 1, 0, 123456));

		assertEquals(Collections.emptyList(), SelfCheckSchema.validate(report));
		assertEquals("beta", report.get("channel").getAsString());
		assertEquals("2.0.0-beta.3", report.get("pluginVersion").getAsString());
		assertEquals(3, report.get("accountCount").getAsInt());
		JsonObject load = report.getAsJsonArray("timings").get(0).getAsJsonObject();
		assertEquals("ledger.load", load.get("name").getAsString());
		assertEquals(100, load.get("count").getAsInt());
		assertEquals(50, load.get("p50Ms").getAsDouble(), 0);
		assertEquals(95, load.get("p95Ms").getAsDouble(), 0);
		assertEquals(100, load.get("maxMs").getAsDouble(), 0);
		assertEquals("failing invariants first", "fills_monotonic",
			report.getAsJsonArray("invariants").get(0).getAsJsonObject().get("name").getAsString());
		assertEquals(2, report.getAsJsonObject("storage").get("corruptLines").getAsInt());
		assertEquals(123456, report.getAsJsonObject("storage").get("journalBytes").getAsLong());
	}

	@Test
	public void namesThatAreNotMetricNamesNeverReachTheReport()
	{
		SelfCheckMetrics metrics = new SelfCheckMetrics();
		metrics.invariant("Novitas lots", true);
		metrics.timing("load Armadyl godsword", 3);
		metrics.timing("ok.name", 1);
		JsonObject report = reporter(BETA, metrics, null, tmp.getRoot()).buildReport(StorageCounters.NONE.snapshot());
		assertEquals(Collections.emptyList(), SelfCheckSchema.validate(report));
		assertFalse(report.toString().contains("Novitas"));
		assertFalse(report.toString().contains("Armadyl"));
		assertEquals(0, report.getAsJsonArray("invariants").size());
		assertEquals(1, report.getAsJsonArray("timings").size());
		assertEquals(2, metrics.droppedNames());
	}

	@Test
	public void entriesAreCappedAt64AndFailuresSurviveTheCap()
	{
		SelfCheckMetrics metrics = new SelfCheckMetrics();
		for (int i = 0; i < 100; i++)
		{
			metrics.invariants("inv_" + i, 10, 0);
			metrics.timing("t_" + i, i);
		}
		metrics.invariants("broken", 0, 1);
		JsonObject report = reporter(BETA, metrics, null, tmp.getRoot()).buildReport(StorageCounters.NONE.snapshot());
		assertEquals(Collections.emptyList(), SelfCheckSchema.validate(report));
		assertEquals(64, report.getAsJsonArray("invariants").size());
		assertEquals("broken", report.getAsJsonArray("invariants").get(0).getAsJsonObject().get("name").getAsString());
	}

	@Test
	public void releaseBuildSendsNothingByDefault()
	{
		SelfCheckReporter r = reporter(RELEASE, new SelfCheckMetrics(), null, tmp.getRoot());
		assertFalse(r.enabled());
		r.tick().join();
		assertTrue(requests.isEmpty());
	}

	@Test
	public void releaseBuildSendsWhenTurnedOnAndBetaStopsWhenTurnedOff()
	{
		mode = SelfCheckMode.ON;
		assertTrue(reporter(RELEASE, new SelfCheckMetrics(), null, tmp.getRoot()).enabled());
		mode = SelfCheckMode.OFF;
		assertFalse(reporter(BETA, new SelfCheckMetrics(), null, tmp.getRoot()).enabled());
	}

	@Test
	public void betaBuildSendsAtMostOnceADay() throws Exception
	{
		SelfCheckReporter r = reporter(BETA, new SelfCheckMetrics(), null, tmp.getRoot());
		r.tick().join();
		assertEquals(1, requests.size());
		assertEquals("https://beta.osrs.cloud/api/plugin/v1/selfcheck", requests.get(0).url().toString());
		assertEquals("POST", requests.get(0).method());
		assertEquals(com.flippingutilities.utilities.HttpHeaders.userAgent(), requests.get(0).header("User-Agent"));
		assertTrue(requests.get(0).body().contentType().toString().startsWith("application/json"));
		assertEquals(Collections.emptyList(), SelfCheckSchema.validate(new JsonParser().parse(bodies.get(0)).getAsJsonObject()));

		clock.addAndGet(SelfCheckReporter.DAY_MS - 1);
		r.tick().join();
		assertEquals(1, requests.size());
		clock.addAndGet(1);
		r.tick().join();
		assertEquals(2, requests.size());
	}

	@Test
	public void installIdIsRandomStableAndNotTheAccount() throws Exception
	{
		SelfCheckReporter r = reporter(BETA, new SelfCheckMetrics(), null, tmp.getRoot());
		r.tick().join();
		String id = new JsonParser().parse(bodies.get(0)).getAsJsonObject().get("installId").getAsString();
		assertTrue(SelfCheckState.validInstallId(id));
		assertEquals("kept across restarts", id, SelfCheckState.load(Filepath.Unchecked.getRooted(tmp.getRoot().toPath())).installId());
		assertNotEquals("another install gets another id", id, SelfCheckState.load(Filepath.Unchecked.getRooted(tmp.newFolder().toPath())).installId());
	}

	@Test
	public void storageCountsAreSentAsChangesAndKeptUntilAccepted() throws Exception
	{
		StorageCounters.Snapshot[] totals = {new StorageCounters.Snapshot(3, 0, 1, 0)};
		SelfCheckReporter r = reporter(BETA, new SelfCheckMetrics(), () -> totals[0], tmp.getRoot());

		status = 503;
		assertFalse(r.send(false).join());
		status = 204;
		assertTrue(r.send(false).join());
		JsonObject accepted = new JsonParser().parse(bodies.get(1)).getAsJsonObject();
		assertEquals("a dropped report doesn't lose the counts", 3, accepted.getAsJsonObject("storage").get("corruptLines").getAsInt());

		totals[0] = new StorageCounters.Snapshot(5, 1, 1, 0);
		r.send(false).join();
		JsonObject next = new JsonParser().parse(bodies.get(2)).getAsJsonObject().getAsJsonObject("storage");
		assertEquals(2, next.get("corruptLines").getAsInt());
		assertEquals(1, next.get("repairedTails").getAsInt());
		assertEquals(0, next.get("failedLoads").getAsInt());
	}

	@Test
	public void corruptionSendsRightAwayButAtMostHourly() throws Exception
	{
		SelfCheckReporter r = reporter(BETA, new SelfCheckMetrics(), null, tmp.getRoot());
		r.tick().join(); // the daily one
		assertEquals(1, requests.size());
		assertTrue(r.send(true).join());
		assertEquals(2, requests.size());
		File state = new File(tmp.getRoot(), SelfCheckState.FILE);
		String saved = new String(Files.readAllBytes(state.toPath()), StandardCharsets.UTF_8);
		assertTrue(saved.contains("lastCorruptionSentAt"));
		assertEquals(clock.get(), SelfCheckState.load(Filepath.Unchecked.getRooted(tmp.getRoot().toPath())).lastCorruptionSentAt());
	}

	@Test
	public void anOlderBuildsSelfcheckJsonIsMovedToTheSpecialName() throws Exception
	{
		String id = "1b4e28ba-2fa1-41d2-883f-0016d3cca427";
		File legacy = new File(tmp.getRoot(), SelfCheckState.LEGACY_FILE);
		Files.write(legacy.toPath(), ("{\"installId\":\"" + id + "\",\"lastSentAt\":5,\"corruptLines\":2}")
			.getBytes(StandardCharsets.UTF_8));

		SelfCheckState s = SelfCheckState.load(Filepath.Unchecked.getRooted(tmp.getRoot().toPath()));
		assertEquals("the install id survives the rename", id, s.installId());
		assertEquals(5, s.lastSentAt());
		assertEquals(2, s.reportedStorage().corruptLines);
		assertFalse("1.x no longer sees a selfcheck account", legacy.exists());
		assertTrue(new File(tmp.getRoot(), SelfCheckState.FILE).isFile());

		// an older build run again recreates it: the new file wins, the stray one goes
		Files.write(legacy.toPath(), "{\"installId\":\"2b4e28ba-2fa1-41d2-883f-0016d3cca427\"}".getBytes(StandardCharsets.UTF_8));
		assertEquals(id, SelfCheckState.load(Filepath.Unchecked.getRooted(tmp.getRoot().toPath())).installId());
		assertFalse(legacy.exists());
	}

	@Test
	public void aRealAccountCalledSelfcheckIsLeftAlone() throws Exception
	{
		File legacy = new File(tmp.getRoot(), SelfCheckState.LEGACY_FILE);
		byte[] account = ("{\"installId\":\"1b4e28ba-2fa1-41d2-883f-0016d3cca427\",\"trades\":[],"
			+ "\"sessionStartTime\":1}").getBytes(StandardCharsets.UTF_8);
		Files.write(legacy.toPath(), account);
		SelfCheckState.load(Filepath.Unchecked.getRooted(tmp.getRoot().toPath()));
		assertTrue(legacy.exists());
		assertEquals(new String(account, StandardCharsets.UTF_8), new String(Files.readAllBytes(legacy.toPath()), StandardCharsets.UTF_8));
		assertFalse(new File(tmp.getRoot(), SelfCheckState.FILE).exists());

		Files.write(legacy.toPath(), "{\"trades\":[]}".getBytes(StandardCharsets.UTF_8));
		SelfCheckState.load(Filepath.Unchecked.getRooted(tmp.getRoot().toPath()));
		assertTrue("no install id: not ours", legacy.exists());
		Files.write(legacy.toPath(), "not json".getBytes(StandardCharsets.UTF_8));
		SelfCheckState.load(Filepath.Unchecked.getRooted(tmp.getRoot().toPath()));
		assertTrue(legacy.exists());
	}

	@Test
	public void turnedOffItKeepsNoBacklog()
	{
		SelfCheckMetrics metrics = new SelfCheckMetrics();
		mode = SelfCheckMode.OFF;
		SelfCheckReporter r = reporter(BETA, metrics, null, tmp.getRoot());
		metrics.timing("v1.save", 5);
		r.tick().join();
		assertTrue(requests.isEmpty());
		assertTrue(metrics.drain().timings.isEmpty());
	}

	@Test
	public void buildChannelComesFromThePropertyOrTheVersionSuffix()
	{
		assertEquals(BuildInfo.Channel.BETA, BuildInfoAccess.from("2.0.0", "beta").channel());
		assertEquals(BuildInfo.Channel.BETA, BuildInfoAccess.from("2.0.0-beta.3", "").channel());
		assertEquals(BuildInfo.Channel.RELEASE, BuildInfoAccess.from("2.0.0", "").channel());
		assertEquals(BuildInfo.Channel.DEV, BuildInfoAccess.from("2.0.0-SNAPSHOT", null).channel());
		assertEquals("unexpanded resource = dev build", BuildInfo.Channel.DEV, BuildInfoAccess.from("${version}", "${channel}").channel());
		assertEquals(BuildInfo.Channel.DEV, BuildInfoAccess.from(null, null).channel());
		assertEquals(BuildInfo.Channel.RELEASE, BuildInfoAccess.from("2.0.0", "nonsense").channel());
	}

	@Test
	public void gradleFillsInTheBuildInfoResource()
	{
		BuildInfo b = BuildInfo.get();
		assertFalse(b.version().contains("$"));
		assertFalse("tests run on a processed classpath", "dev".equals(b.version()));
	}

	@Test
	public void osAndVersionsAreMappedToTheSiteValues()
	{
		assertEquals("windows", SelfCheckReport.os("Windows 11"));
		assertEquals("macos", SelfCheckReport.os("Mac OS X"));
		assertEquals("linux", SelfCheckReport.os("Linux"));
		assertEquals("other", SelfCheckReport.os("FreeBSD"));
		assertEquals("11.0.32", SelfCheckReport.version("11.0.32"));
		assertEquals("1.11.20", SelfCheckReport.version("1.11.20 (snapshot)"));
		assertEquals(null, SelfCheckReport.version("weird/version"));
	}
}
