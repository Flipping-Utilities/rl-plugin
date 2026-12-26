package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.PressRow;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.sync.SyncV2Status;
import com.flippingutilities.v2.ui.model.CloudSnapshot;
import com.flippingutilities.v2.ui.model.DataSnapshot;
import com.flippingutilities.v2.ui.model.OldNameBack;
import com.flippingutilities.v2.ui.model.RestoreCheck;
import com.flippingutilities.v2.ui.sample.SampleData;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import java.awt.Component;
import java.awt.Container;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import javax.swing.JCheckBox;
import javax.swing.SwingUtilities;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/** The settings, osrs.cloud, and backup and data pages: what they say in each state, and what their buttons do. */
public class SettingsPagesTest
{
	private interface Body
	{
		void run() throws Exception;
	}

	private static void edt(Body body) throws Exception
	{
		Throwable[] failed = new Throwable[1];
		SwingUtilities.invokeAndWait(() ->
		{
			try
			{
				body.run();
			}
			catch (Throwable t)
			{
				failed[0] = t;
			}
		});
		if (failed[0] != null)
		{
			throw new AssertionError(failed[0]);
		}
	}

	private static SettingsRenders.Run opened()
	{
		SettingsRenders.Run r = new SettingsRenders.Run();
		r.open();
		return r;
	}

	/** Every word that shows. */
	private static String text(Container c)
	{
		StringBuilder sb = new StringBuilder();
		for (Component k : c.getComponents())
		{
			if (!k.isVisible())
			{
				continue;
			}
			sb.append(k instanceof Txt ? ((Txt) k).plainText() : k instanceof WrapText ? ((WrapText) k).plainText()
				: k instanceof FlatButton ? ((FlatButton) k).getText() : k instanceof JCheckBox ? ((JCheckBox) k).getText()
				: k instanceof PressRow ? ((PressRow) k).accessibleText() : "").append('\n');
			if (k instanceof Container)
			{
				sb.append(text((Container) k));
			}
		}
		return sb.toString();
	}

	/** The button that shows with this text, or null. */
	static FlatButton button(Container in, String text)
	{
		for (Component k : in.getComponents())
		{
			if (!k.isVisible())
			{
				continue;
			}
			if (k instanceof FlatButton && ((FlatButton) k).getText().equals(text))
			{
				return (FlatButton) k;
			}
			FlatButton found = k instanceof Container ? button((Container) k, text) : null;
			if (found != null)
			{
				return found;
			}
		}
		return null;
	}

	// ------------------------------------------------------------------ osrs.cloud

	@Test
	public void whatIsSentStandsNextToTheSignIn() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			CloudScreen s = r.cloud();
			String words = text(s);
			assertTrue(words, words.contains("GE trades, offers and IP address"));
			assertTrue(words, words.contains("a 3rd party not controlled or verified by the RuneLite developers"));
			assertTrue("every PC first: " + words, words.contains(CloudScreen.EVERY_PC));
			assertNull("no switches to think about before signing in", button(s, "Sync now"));
			button(s, "Sign in with Discord").doClick();
			assertEquals(Collections.singletonList("signIn"), r.cloud.calls);
			assertNull("pressing it twice starts one", button(s, "Sign in with Discord"));

			r.cloud.withCode();
			s.refresh();
			assertTrue(text(s), text(s).contains("WXYZ-2345"));
			assertTrue("until when", text(s).contains("before 18:10"));
			button(s, "Open the page again").doClick();
			button(s, "Cancel").doClick();
			assertNotNull(button(s, "Sign in with Discord"));
			assertEquals(java.util.Arrays.asList("signIn", "openSignInPage", "cancelSignIn"), r.cloud.calls);
		});
	}

	@Test
	public void everyProblemAndSyncStateHasItsWords() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			CloudScreen s = r.cloud();
			for (CloudSnapshot.Problem p : CloudSnapshot.Problem.values())
			{
				r.cloud.set(b -> b.signIn(CloudSnapshot.SignIn.SIGNED_OUT).problem(p));
				r.panel.refreshAll();
				assertTrue(p + ": " + text(s), text(s).contains(CloudWords.problem(p)));
				assertEquals("Sign in", r.panel.cloudButton().word());
			}
			for (CloudSnapshot.Sync state : CloudSnapshot.Sync.values())
			{
				r.cloud.signedIn(state);
				r.panel.refreshAll();
				String words = text(s);
				assertTrue(state + ": " + words, words.contains(CloudWords.state(r.cloud.cloud(), r.now)));
				assertTrue(words, words.contains("Signed in as Novi"));
				assertEquals(state.toString(), state.isProblem(), words.contains("Your trades are safe here"));
				assertEquals(state.toString(), state != CloudSnapshot.Sync.PLUGIN_TOO_OLD, s.syncNowButton().isVisible());
				assertEquals(state.toString(), state.isProblem(), CloudWords.glyph(r.cloud.cloud()) == Glyph.ALERT);
				assertTrue(r.panel.cloudButton().accessibleText(), r.panel.cloudButton().accessibleText()
					.contains(CloudWords.state(r.cloud.cloud(), r.now)));
			}
		});
	}

	@Test
	public void theSwitchesAndSignOut() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			r.cloud.signedIn(CloudSnapshot.Sync.SYNCED);
			CloudScreen s = r.cloud();
			s.tradesRow().box().doClick();
			assertEquals("SYNC_TRADES=false", r.cloud.calls.get(0));
			assertFalse(s.tradesRow().box().isSelected());
			assertTrue(text(s), text(s).contains("Your trades stay on this computer. Your live offers are still sent."));
			button(s, "Turn on").doClick();
			assertTrue(s.tradesRow().box().isSelected());
			button(s, "Sync now").doClick();
			button(s, "Sign out").doClick();
			assertEquals(java.util.Arrays.asList("SYNC_TRADES=false", "SYNC_TRADES=true", "syncNow", "signOut"), r.cloud.calls);
			assertNotNull(button(s, "Sign in with Discord"));
		});
	}

	/** The accounts are named above the button that starts sending them, and signed in there is the same list. */
	@Test
	public void eachAccountCanStayOnThisComputer() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			r.cloud.accounts();
			CloudScreen s = r.cloud();
			s.refresh();
			String words = text(s);
			assertTrue(words, words.indexOf("Old main") > 0 && words.indexOf("Old main") < words.indexOf("Sign in with Discord"));
			assertTrue(words, words.contains("Zezima isn't sent: whose it is isn't known until you log in to it."));
			assertFalse(words, words.contains("Off: this computer"));
			assertEquals("both on", java.util.Arrays.asList(true, true),
				s.accounts().boxes().values().stream().map(b -> b.isSelected()).collect(java.util.stream.Collectors.toList()));
			s.accounts().boxes().get("22").doClick();
			assertEquals("before anything is sent", Collections.singletonList("22=false"), r.cloud.calls);
			assertTrue(text(s), text(s).contains("Off: this computer sends nothing more of it. Another one that has the account can still sync it."));

			r.cloud.signedIn(CloudSnapshot.Sync.SYNCED).set(b -> b.linkedWaiting(2));
			s.refresh();
			words = text(s);
			assertTrue(words, words.contains("2 sales aren't sent: they were bought on an account that is off."));
			assertFalse(s.accounts().boxes().get("22").isSelected());
			javax.swing.JCheckBox box = s.accounts().boxes().get("22");
			box.doClick();
			assertSame("a refresh keeps the box, and the keyboard on it", box, s.accounts().boxes().get("22"));
			assertEquals(java.util.Arrays.asList("22=false", "22=true"), r.cloud.calls);
		});
	}

	/** A file nobody logs in to any more can be the old name of the account that is played. */
	@Test
	public void aFileThatIsntSentLeadsToTheQuestionAboutTheOldName() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			r.data.oldNames = Collections.singletonList(SampleData.oldName("Zezima", 1_234, 2021, 2025, 0));
			CloudScreen s = r.cloud();
			assertNull("no file waits", button(s, "Renamed?"));
			r.cloud.accounts();
			s.refresh();
			button(s, "Renamed?").doClick();
			assertTrue("asked for the account in the sidebar", text(r.panel).contains("Which of these was Novitas before?"));
			assertTrue("nothing done yet: " + r.cloud.calls, r.cloud.calls.isEmpty());
			r.cloud();
			r.cloud.signedIn(CloudSnapshot.Sync.SYNCED);
			s.refresh();
			assertNotNull("signed in too", button(s, "Renamed?"));
		});
	}

	@Test
	public void twoAccountsWithTheSameTradesSaySo() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			r.cloud.sameTrades(SyncV2Status.Shared.Why.ASK, SyncV2Status.Shared.Why.ASK);
			CloudScreen s = r.cloud();
			s.refresh();
			assertTrue(text(s), text(s).contains("Novitas has the same 1.x trades, so neither sends them. Switch off or delete the account they aren't from. Then the other one sends them."));
			assertTrue(text(s), text(s).contains("Old main has the same 1.x trades"));
			assertNull(s.accounts().again("22"));
			r.cloud.sameTrades(SyncV2Status.Shared.Why.SYNCED, SyncV2Status.Shared.Why.FILE);
			s.refresh();
			assertTrue(text(s), text(s).contains("Its 1.x trades that Old main has too are synced as Old main's."));
			assertTrue(text(s), text(s).contains("The 1.x file Novitas has the same trades, so they aren't sent."));
		});
	}

	@Test
	public void anAccountThatIsGoneFromTheSiteCanBeSentAgain() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			r.cloud.gone(CloudSnapshot.Gone.REMOVED);
			CloudScreen s = r.cloud();
			s.refresh();
			String words = text(s);
			assertTrue(words, words.contains("You removed it on osrs.cloud. Allow it there, then send it again."));
			assertNull("the other one is there", s.accounts().again("11"));
			r.cloud.gone(CloudSnapshot.Gone.VANISHED);
			s.refresh();
			assertTrue(text(s), text(s).contains("It isn't on osrs.cloud any more."));
			s.accounts().again("22").doClick();
			assertEquals(Collections.singletonList("again 22"), r.cloud.calls);
			assertNull("until the site answers", s.accounts().again("22"));
			assertFalse(text(s), text(s).contains("any more"));
		});
	}

	// ------------------------------------------------------------------ backup and data

	@Test
	public void restoringSaysWhatItReplacesAndAsksOnce() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			DataScreen s = r.data();
			s.restoreRow().press();
			assertTrue(text(s.restoreCard()), text(s.restoreCard()).contains("the upgrade"));
			button(s.restoreCard(), "From a backup file…").doClick();
			String asks = text(s.restoreCard());
			assertTrue(asks, asks.contains("Replace the history of Novitas with your backup file of 18 Dec 2026 15:00?"));
			assertTrue(asks, asks.contains("14 newer offers aren't in it"));
			assertTrue(asks, asks.contains("What you have now is kept as an automatic backup"));
			assertEquals("only read so far", Collections.singletonList("check Novitas-backup-2026-11-02.jsonl"), r.data.calls);

			button(s.restoreCard(), "Cancel").doClick();
			assertFalse(s.restoreCard().isVisible());
			assertEquals(1, r.data.calls.size());

			r.cloud.signedIn(CloudSnapshot.Sync.SYNCED);
			s.restoreRow().press();
			button(s.restoreCard(), "From a backup file…").doClick();
			assertTrue(text(s.restoreCard()), text(s.restoreCard()).contains("osrs.cloud adds them again. To go back without them, turn sync off first."));
			button(s.restoreCard(), "Replace").doClick();
			assertEquals("restore " + SampleSidebarData.NOVITAS + " Novitas-backup-2026-11-02.jsonl", r.data.calls.get(2));
			assertFalse(s.restoreCard().isVisible());
			r.panel.toastView().undoButton().doClick();
			assertEquals("undo restore", r.data.calls.get(3));
		});
	}

	@Test
	public void aBackupThatCantBeUsedSaysWhyAndOffersNothingToPress() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			r.data.backups = false;
			r.data.check = RestoreCheck.refused("This backup is of Pak hem, not Novitas");
			DataScreen s = r.data();
			s.restoreRow().press();
			assertTrue(text(s.restoreCard()), text(s.restoreCard()).contains("This backup is of Pak hem, not Novitas."));
			assertNull(button(s.restoreCard(), "Replace"));
		});
	}

	@Test
	public void deletingAsksOnceAndCanBeUndoneNowOrLater() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			DataScreen s = r.data();
			assertEquals("the account being played", "Log out of Novitas first", s.deleteRow().state());
			s.deleteRow().press();
			assertFalse(s.deleteCard().isVisible());

			r.pakHem();
			s.refresh();
			assertEquals("All of Pak hem on this computer", s.deleteRow().state());
			s.deleteRow().press();
			assertTrue(r.data.calls.isEmpty());
			assertTrue(text(s.deleteCard()), text(s.deleteCard()).contains("Delete every trade of Pak hem from this computer?"));
			assertFalse("not signed in: nothing about the site", text(s.deleteCard()).contains("osrs.cloud"));
			button(s.deleteCard(), "Delete").doClick();
			assertEquals("the 1.x file stays unless ticked", "delete " + SampleSidebarData.PAK_HEM + " false", r.data.calls.get(0));
			assertTrue(text(s.deletedList()), text(s.deletedList()).contains("Pak hem"));

			r.panel.toastView().undoButton().doClick();
			assertFalse("undone", s.deletedList().isVisible());

			s.deleteRow().press();
			button(s.deleteCard(), "Delete").doClick();
			button(s.deletedList(), "Bring back").doClick();
			assertEquals("bringBack k-" + SampleSidebarData.PAK_HEM, r.data.calls.get(2));
			assertFalse(s.deletedList().isVisible());

			r.cloud.signedIn(CloudSnapshot.Sync.SYNCED);
			s.deleteRow().press();
			assertTrue(text(s.deleteCard()), text(s.deleteCard()).contains("osrs.cloud also brings it back at the next login"));
			assertFalse(text(s.deleteCard()), text(s.deleteCard()).contains("Only this page"));
			button(s.deleteCard(), "Cancel").doClick();
			r.data.unsent = 3;
			s.refresh();
			s.deleteRow().press();
			assertTrue(text(s.deleteCard()), text(s.deleteCard()).contains("3 trades of Pak hem aren't on osrs.cloud. Only this page can bring them back."));
			assertTrue(text(s.deleteCard()), text(s.deleteCard()).contains("osrs.cloud also brings the rest back at the next login"));
			button(s.deleteCard(), "Cancel").doClick();
			r.data.unsent = null;
			s.refresh();
			s.deleteRow().press();
			assertTrue(text(s.deleteCard()), text(s.deleteCard()).contains("osrs.cloud doesn't have the trades of Pak hem. Only this page can bring them back."));
			assertFalse(text(s.deleteCard()), text(s.deleteCard()).contains("next login"));
			r.data.unsent = 0;
			s.refresh();
			button(s.deleteCard(), "Cancel").doClick();
			r.cloud.signedIn(CloudSnapshot.Sync.OFF);
			s.deleteRow().press();
			assertTrue(text(s.deleteCard()), text(s.deleteCard()).contains("Your copy on osrs.cloud stays"));
		});
	}

	@Test
	public void anOldNameIsAskedAsWhatItIs() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			DataScreen s = r.data();
			assertFalse("nothing waits: no question", s.oldNameRow().getParent().isVisible());
			r.data.oldNames = Collections.singletonList(DataSnapshot.OldName.builder().file("Old name.json").name("Old name").build());
			s.refresh();
			s.oldNameRow().press();
			button(s.oldNameCard(), "Old name").doClick();
			assertFalse("nobody can tell whose it is yet", button(s.oldNameCard(), "Yes, add it").isEnabled());
			r.data.oldNames = Collections.singletonList(SampleData.oldName("Old name", 1_234, 2021, 2025, -5_600_000));
			s.refresh();
			for (String fact : new String[]{"Is Old name the old name of Novitas?", "Old name.json", "1,234, 2021 to 2025", "-5.60M", "Will be added to\nNovitas"})
			{
				assertTrue(fact + " in the question that stayed open:\n" + text(s.oldNameCard()), text(s.oldNameCard()).contains(fact));
			}
			assertTrue(button(s.oldNameCard(), "Yes, add it").isEnabled());
			assertTrue(text(s.oldNameCard()), text(s.oldNameCard()).contains("you can take it out again here."));
			button(s.oldNameCard(), "No").doClick();
			button(s.oldNameCard(), "Old name").doClick();
			s.oldNameRow().press();
			s.oldNameRow().press();
			assertTrue("closed and opened: the list again", text(s.oldNameCard()).contains("Which of these"));
			button(s.oldNameCard(), "Old name").doClick();
			assertTrue("nothing yet", r.data.calls.isEmpty());
			button(s.oldNameCard(), "Yes, add it").doClick();
			assertEquals("takeOver " + SampleSidebarData.NOVITAS + " Old name.json", r.data.calls.get(0));

			s.refresh();
			assertEquals("From Old name", s.oldNameRow().state());
			r.panel.openOldName(SampleSidebarData.PAK_HEM);
			assertEquals("the page goes to that account", SampleSidebarData.PAK_HEM, r.state.getAccountId());
			r.data.back = OldNameBack.refused("Log out of Pak hem in the other RuneLite client first");
			button(s.oldNameCard(), "Take it out…").doClick();
			assertTrue(text(s.oldNameCard()), text(s.oldNameCard()).contains("Log out of Pak hem in the other RuneLite client first."));
			assertNull(button(s.oldNameCard(), "Take it out"));
			button(s.oldNameCard(), "Close").doClick();
			for (int[] n : new int[][]{{0, 1_234}, {100, 1}, {100, 20}})
			{
				r.data.back = new OldNameBack(null, n[0], 1_290 - n[0], 0, n[1]);
				s.oldNameRow().press();
				button(s.oldNameCard(), "Take it out…").doClick();
				String says = text(s.oldNameCard());
				assertTrue(says, says.contains(n[0] == 0 ? "Another computer added these trades first, so they stay. Take the history out there too."
					: n[1] == 1 ? "Another computer added 1 trade of it first, so that one stays." : "Another computer added 20 trades of it first, so those stay."));
				button(s.oldNameCard(), "Cancel").doClick();
			}
			r.data.back = new OldNameBack(null, 1_234, 56, 3, 0);
			s.oldNameRow().press();
			button(s.oldNameCard(), "Take it out…").doClick();
			// a backup is made meanwhile: the question stays
			r.data.backups = !r.data.backups;
			s.refresh();
			String t = text(s.oldNameCard());
			assertTrue(t, t.contains("Trades taken out") && t.contains("1,234") && t.contains("Trades that stay") && t.contains("Your answers taken out with them"));
			button(s.oldNameCard(), "Take it out").doClick();
			assertEquals("giveBack " + SampleSidebarData.PAK_HEM, r.data.calls.get(r.data.calls.size() - 1));
		});
	}

	/** While it is added its file waits for nobody: with only one, the row used to go, and what it says with it. */
	@Test
	public void theRowStaysWhileTheHistoryIsAdded() throws Exception
	{
		SettingsRenders.Run r = new SettingsRenders.Run();
		Deque<Runnable> waiting = new ArrayDeque<>();
		edt(() ->
		{
			r.open();
			r.ctl = new SidebarController(r.ctl.sources(), r.state, null, waiting::add, Runnable::run, Runnable::run);
			r.panel = new SidebarPanel(r.ctl, null);
			r.panel.refreshAll();
			// the page is there before the file is: the link unfolds it when it comes
			r.panel.openOldName(SampleSidebarData.NOVITAS);
			DataScreen s = r.data();
			assertFalse(s.oldNameRow().getParent().isVisible());
			r.data.oldNames = Collections.singletonList(SampleData.oldName("Old name", 1_234, 2021, 2025, 0));
			s.refresh();
			button(s.oldNameCard(), "Old name").doClick();
			button(s.oldNameCard(), "Yes, add it").doClick();
			r.data.oldNames = Collections.emptyList();
			s.refresh();
			assertTrue(s.oldNameRow().getParent().isVisible());
			assertEquals("Adding the history…", s.oldNameRow().state());
			assertFalse("nothing to pick", s.oldNameCard().isVisible());
			waiting.poll().run();
			assertEquals("From Old name", s.oldNameRow().state());
		});
	}

	@Test
	public void anotherAccountOrPageClosesAnOpenQuestion() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			r.pakHem();
			DataScreen s = r.data();
			s.deleteRow().press();
			assertTrue(s.deleteCard().isVisible());
			r.state.setAccountId(SampleSidebarData.NOVITAS);
			s.refresh();
			assertFalse("it was about Pak hem", s.deleteCard().isVisible());

			r.pakHem();
			s.refresh();
			s.deleteRow().press();
			r.panel.back();
			r.panel.openData();
			assertFalse(s.deleteCard().isVisible());
		});
	}

	@Test
	public void aLongActionShowsOnEveryVisitAndHoldsTheOthersBack() throws Exception
	{
		SettingsRenders.Run r = new SettingsRenders.Run();
		Deque<Runnable> waiting = new ArrayDeque<>();
		edt(() ->
		{
			r.open();
			SidebarController ctl = new SidebarController(r.ctl.sources(), r.state, null, waiting::add, Runnable::run, Runnable::run);
			r.ctl = ctl;
			r.panel = new SidebarPanel(ctl, null);
			r.panel.refreshAll();
			DataScreen s = r.data();
			s.backupRow().press();
			assertEquals("Backing up…", s.backupRow().state());
			assertTrue(s.backupRow().isOff());
			assertTrue(s.restoreRow().isOff());
			assertTrue(s.csvRow().isOff());
			assertFalse(s.csvButton().isEnabled());

			r.panel.back();
			r.panel.openData();
			assertEquals("still at it", "Backing up…", s.backupRow().state());

			waiting.poll().run();
			assertEquals("All of Novitas in one file", s.backupRow().state());
			assertFalse(s.backupRow().isOff());
			assertTrue(r.panel.toastView().text(), r.panel.toastView().text().contains("Novitas backed up to Novitas-backup-"));
		});
	}

	@Test
	public void allAccountsGoInOneFile() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			r.state.setAllAccounts(true);
			r.panel.refreshAll();
			DataScreen s = r.data();
			assertTrue("one account at a time", s.restoreRow().isOff());
			assertTrue("one account at a time", s.deleteRow().isOff());
			s.backupRow().press();
			assertTrue(r.data.calls.get(0), r.data.calls.get(0).startsWith("backup all all-accounts-backup-"));
			s.csvRow().press();
			s.csvButton().doClick();
			assertEquals("spreadsheet all TRANSACTIONS ALL_TIME", r.data.calls.get(1));
		});
	}

	@Test
	public void withoutARuntimeOrAnAccountItSaysSo() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			r.data.running = false;
			DataScreen s = r.data();
			assertTrue(text(s).contains("Loading your history…"));
			assertFalse(s.backupRow().isVisible());
			r.data.running = true;
			r.data.withoutAccounts();
			s.refresh();
			assertTrue(text(s).contains("Log in to the game"));
		});
	}

	@Test
	public void oneThingIsOpenAtATimeAndARefreshKeepsIt() throws Exception
	{
		edt(() ->
		{
			SettingsRenders.Run r = opened();
			DataScreen s = r.data();
			s.restoreRow().press();
			s.csvRow().press();
			assertFalse(s.restoreCard().isVisible());
			assertTrue(s.csvButton().getParent().isVisible());
			s.refresh();
			assertTrue(s.csvButton().getParent().isVisible());
			s.v1Row().press();
			assertFalse(s.csvButton().getParent().isVisible());
			assertTrue(text(s), text(s).contains("without your 2.0 trades"));
			button(s, "Add my 2.0 trades to it").doClick();
			assertEquals(Collections.singletonList("writeV1"), r.data.calls);
		});
	}
}
