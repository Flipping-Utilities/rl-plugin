package com.flippingutilities.ui;

import org.junit.Test;

import javax.swing.SwingUtilities;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.*;

/**
 * FlippingPlugin and OsrsCloudHandler change the account dropdown from the client thread (logins, account files
 * changing on disk, osrs.cloud sync). Those changes must reach the combo box on the EDT, where its listener switches the
 * viewed account.
 */
public class AccountSelectorThreadingTest
{
	@Test
	public void changesFromOtherThreadsAreAppliedOnTheEdtInOrder() throws Exception
	{
		MasterPanel.AccountSelector[] selector = new MasterPanel.AccountSelector[1];
		SwingUtilities.invokeAndWait(() -> selector[0] = new MasterPanel.AccountSelector());
		List<Boolean> listenerOnEdt = new CopyOnWriteArrayList<>();
		selector[0].addItemListener(event -> listenerOnEdt.add(SwingUtilities.isEventDispatchThread()));

		try (EdtGate gate = EdtGate.hold())
		{
			selector[0].addItem("Zezima");
			//a second login event or a directory update for the same account, queued before the first add ran
			selector[0].addItem("Zezima");
			selector[0].addItem("Lynx Titan");
			selector[0].setSelectedItem("Lynx Titan");
			selector[0].setVisible(true);
			assertEquals("the combo box was changed off the EDT", 0, selector[0].getItemCount());
		}

		SwingUtilities.invokeAndWait(() -> {
			assertEquals(2, selector[0].getItemCount());
			assertEquals("Zezima", selector[0].getItemAt(0));
			assertEquals("Lynx Titan", selector[0].getItemAt(1));
			assertEquals("Lynx Titan", selector[0].getSelectedItem());
			assertTrue(selector[0].isVisible());
		});
		assertFalse(listenerOnEdt.isEmpty());
		assertFalse("the view switch ran off the EDT", listenerOnEdt.contains(false));

		try (EdtGate gate = EdtGate.hold())
		{
			selector[0].removeItem("Zezima");
			selector[0].setVisible(false);
		}
		SwingUtilities.invokeAndWait(() -> {
			assertEquals(1, selector[0].getItemCount());
			assertFalse(selector[0].isVisible());
		});
	}
}
