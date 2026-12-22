package com.flippingutilities.ui.uiutilities;

import org.junit.Assume;
import org.junit.Test;

import javax.swing.JDialog;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.Dimension;
import java.awt.GraphicsEnvironment;

import static org.junit.Assert.*;

/**
 * The profile/login panel is one instance opened from two dialogs (the classic sidebar's and the 2.0 sidebar's). A
 * component has a single parent, so each dialog must take the panel back when it is opened, or it shows up empty.
 */
public class SharedPanelDialogTest
{
	@Test
	public void eachDialogTakesTheSharedPanelBackWhenItIsOpened() throws Exception
	{
		Assume.assumeFalse("dialogs need a display", GraphicsEnvironment.isHeadless());
		SwingUtilities.invokeAndWait(() -> {
			JPanel shared = new JPanel();
			shared.setPreferredSize(new Dimension(240, 160));
			JDialog classic = UIUtilities.createModalFromPanel(null, shared);
			JDialog v2 = UIUtilities.createModalFromPanel(null, shared);
			try
			{
				v2.pack();
				assertSame(v2.getContentPane(), shared.getParent());

				//the classic dialog, opened after the 2.0 one took the panel
				classic.pack();
				assertSame(classic.getContentPane(), shared.getParent());
				assertTrue("the classic dialog came up empty", classic.getContentPane().getPreferredSize().width >= 240);
				assertEquals(0, v2.getContentPane().getComponentCount());

				v2.pack();
				assertSame(v2.getContentPane(), shared.getParent());
				assertEquals(0, classic.getContentPane().getComponentCount());
			}
			finally
			{
				classic.dispose();
				v2.dispose();
			}
		});
	}
}
