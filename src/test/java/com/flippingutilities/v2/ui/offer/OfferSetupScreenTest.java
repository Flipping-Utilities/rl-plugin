package com.flippingutilities.v2.ui.offer;

import com.flippingutilities.model.Option;
import com.flippingutilities.v2.ui.Nav;
import com.flippingutilities.v2.ui.SidebarController;
import com.flippingutilities.v2.ui.SidebarSources;
import com.flippingutilities.v2.ui.SidebarViewState;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.OfferSetupSource;
import com.flippingutilities.v2.ui.model.OfferSetupSource.OptionRow;
import java.awt.Component;
import java.awt.Container;
import java.awt.event.KeyEvent;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.swing.SwingUtilities;
import org.junit.Test;

import static org.junit.Assert.*;

/** The offer setup screen binds the source's rows and saves whole edited lists through the controller. */
public class OfferSetupScreenTest
{
	/** A Nav whose calls do nothing (the screen only goes back). */
	static Nav nav()
	{
		return (Nav) Proxy.newProxyInstance(Nav.class.getClassLoader(), new Class<?>[]{Nav.class}, (p, m, a) -> null);
	}

	/** The first FlatButton labelled {@code text} under {@code c}. */
	static FlatButton button(Container c, String text)
	{
		for (Component k : c.getComponents())
		{
			if (k instanceof FlatButton && text.equals(((FlatButton) k).getText()))
			{
				return (FlatButton) k;
			}
			if (k instanceof Container)
			{
				FlatButton b = button((Container) k, text);
				if (b != null)
				{
					return b;
				}
			}
		}
		return null;
	}

	@Test
	public void bindsAndSaves() throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		List<List<OptionRow>> saved = new ArrayList<>();
		List<OptionRow> rows = Arrays.asList(new OptionRow(false, Option.UNDERCUT, "+0", KeyEvent.VK_U, 0),
			new OptionRow(true, Option.GE_LIMIT, "+0", 0, 0));
		OfferSetupSource source = new OfferSetupSource()
		{
			@Override
			public Snapshot options()
			{
				return new Snapshot(saved.isEmpty() ? rows : saved.get(saved.size() - 1));
			}

			@Override
			public ActionResult save(List<OptionRow> r)
			{
				saved.add(r);
				return ActionResult.done("Offer setup saved", null);
			}
		};
		SwingUtilities.invokeAndWait(() ->
		{
			SidebarController ctl = new SidebarController(SidebarSources.builder().offerSetup(source).build(),
				new SidebarViewState(), null, Runnable::run, Runnable::run);
			OfferSetupScreen screen = new OfferSetupScreen(ctl, nav());
			screen.setSize(242, 700);
			screen.refresh();
			assertEquals(rows, screen.shown());

			button(screen, "Add a quantity option").doClick();
			assertEquals(1, saved.size());
			assertEquals(3, saved.get(0).size());
			assertEquals(Option.GE_LIMIT, saved.get(0).get(2).getProperty());
			assertEquals(saved.get(0), screen.shown());

			screen.bind(null);
			assertEquals("a null snapshot (still loading) keeps the rows", saved.get(0), screen.shown());
			assertTrue(OfferSetupSource.NONE.options().getRows().isEmpty());
			assertFalse(OfferSetupSource.NONE.available());
		});
	}
}
