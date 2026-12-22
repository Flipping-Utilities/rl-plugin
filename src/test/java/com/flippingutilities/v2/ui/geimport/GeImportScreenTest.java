package com.flippingutilities.v2.ui.geimport;

import com.flippingutilities.v2.ui.Nav;
import com.flippingutilities.v2.ui.SidebarController;
import com.flippingutilities.v2.ui.SidebarSources;
import com.flippingutilities.v2.ui.SidebarViewState;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.GeImportSource;
import com.flippingutilities.v2.ui.model.GeImportSource.Row;
import com.flippingutilities.v2.ui.model.GeImportSource.Snapshot;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.swing.SwingUtilities;
import org.junit.Test;

import static org.junit.Assert.*;

/** The GE history screen: untracked entries come ticked, tracked ones can't be, and Add sends the ticked indexes. */
public class GeImportScreenTest
{
	@Test
	public void untrackedComeTickedAndAddSendsThem() throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		List<Set<Integer>> sent = new ArrayList<>();
		boolean[] tracked = {true, false, false};
		GeImportSource source = new GeImportSource()
		{
			@Override
			public Snapshot tab()
			{
				return new Snapshot("tab-1", "Novitas", Arrays.asList(
					new Row(0, 4151, "Abyssal whip", true, 1, 1_500_000, tracked[0]),
					new Row(1, 4151, "Abyssal whip", true, 1, 1_500_000, tracked[1]),
					new Row(2, 560, "Death rune", false, 100, 200, tracked[2])), null);
			}

			@Override
			public ActionResult importRows(String tabId, Set<Integer> indexes)
			{
				assertEquals("the snapshot's own tab", "tab-1", tabId);
				sent.add(indexes);
				indexes.forEach(i -> tracked[i] = true);
				return ActionResult.done("Added " + indexes.size(), null);
			}
		};
		Nav nav = (Nav) Proxy.newProxyInstance(Nav.class.getClassLoader(), new Class<?>[]{Nav.class}, (p, m, a) -> null);
		SwingUtilities.invokeAndWait(() ->
		{
			SidebarController ctl = new SidebarController(SidebarSources.builder().geImport(source).build(),
				new SidebarViewState(), null, Runnable::run, Runnable::run);
			GeImportScreen screen = new GeImportScreen(ctl, nav);
			screen.setSize(242, 700);

			screen.bind(null);
			assertFalse("nothing to add before the tab is opened", screen.addButton().isVisible());

			screen.refresh();
			assertEquals(2, screen.shown().untracked());
			assertEquals(new HashSet<>(Arrays.asList(1, 2)), screen.selected());
			assertEquals("Add 2 trades", screen.addButton().getText());
			assertTrue(screen.addButton().isEnabled());
			assertEquals("bought 1 @ " + com.flippingutilities.v2.ui.UiFormat.price(1_500_000), GeImportScreen.describe(screen.shown().getRows().get(0)));

			screen.addButton().doClick();
			assertEquals(1, sent.size());
			assertEquals(new HashSet<>(Arrays.asList(1, 2)), sent.get(0));
			screen.refresh();
			assertEquals(0, screen.shown().untracked());
			assertTrue(screen.selected().isEmpty());
			assertFalse(screen.addButton().isVisible());

			// not recorded by 2.0: shown, but Add is off with the reason
			screen.bind(new Snapshot("tab-2", "Other", Arrays.asList(new Row(0, 560, "Death rune", true, 5, 200, false)), "Not recorded"));
			assertFalse(screen.addButton().isEnabled());
		});
	}
}
