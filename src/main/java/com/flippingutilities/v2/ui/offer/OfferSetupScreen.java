package com.flippingutilities.v2.ui.offer;

import com.flippingutilities.model.Option;
import com.flippingutilities.v2.ingame.Hotkey;
import com.flippingutilities.v2.ui.Nav;
import com.flippingutilities.v2.ui.Screen;
import com.flippingutilities.v2.ui.SidebarController;
import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.MenuButton;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.OfferSetupSource;
import com.flippingutilities.v2.ui.model.OfferSetupSource.OptionRow;
import java.awt.BorderLayout;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.util.Collections;
import java.util.List;
import javax.swing.BorderFactory;
import javax.swing.JTextField;
import javax.swing.border.EmptyBorder;

/**
 * About › "Offer setup hotkeys…": the price and quantity options the offer setup shows as chips, each with a hotkey,
 * a source and a modifier (2.0's port of the 1.x offer editor). Every edit is saved at once (with an undo toast); the
 * live loop picks the new list up from the profile options.
 * <p>
 * The hotkey box captures the next key press (with Ctrl/Alt/Shift); Backspace clears it, Escape cancels. Keys are
 * matched by key code, so non-QWERTY layouts work.
 */
public class OfferSetupScreen extends Screen
{
	private final Stack prices = new Stack(Theme.GAP);
	private final Stack quantities = new Stack(Theme.GAP);
	private final WrapText empty = WrapText.small("The options load with your history folder.", Theme.DIM);
	private List<OptionRow> shown = Collections.emptyList();
	private boolean bound;

	public OfferSetupScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		BackHeader header = new BackHeader("Offer setup hotkeys", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		body.add(WrapText.small("While you set up a GE offer, each option shows as a chip; its hotkey fills the price or "
			+ "quantity. Changes save at once.", Theme.LIGHT));
		body.add(empty);
		body.add(new SectionHeader("Prices"));
		body.add(prices);
		body.add(FlatButton.ghost("Add a price option", () -> edit(OfferSetupModel.add(shown, false))).alignLeft());
		body.add(new SectionHeader("Quantities"));
		body.add(quantities);
		body.add(FlatButton.ghost("Add a quantity option", () -> edit(OfferSetupModel.add(shown, true))).alignLeft());
		body.add(WrapText.small("Modifiers: +2 adds 2, -5 takes 5 off, *0.9 is 90%.", Theme.DIM));
	}

	private OfferSetupSource source()
	{
		return ctl.sources().getOfferSetup();
	}

	@Override
	public void refresh()
	{
		ctl.load("offerSetup", () -> source().options(), this::bind);
	}

	void bind(OfferSetupSource.Snapshot s)
	{
		List<OptionRow> rows = s == null ? null : s.getRows();
		empty.setVisible(rows == null);
		if (rows == null || (bound && rows.equals(shown)))
		{
			return;
		}
		bound = true;
		shown = rows;
		prices.removeAll();
		quantities.removeAll();
		for (int i = 0; i < rows.size(); i++)
		{
			(rows.get(i).isQuantity() ? quantities : prices).add(new RowView(i, rows.get(i)));
		}
		body.revalidate();
		body.repaint();
	}

	/** Shows the edited list now and saves it (the refresh after the save binds what was stored). */
	private void edit(List<OptionRow> rows)
	{
		if (rows == shown)
		{
			return;
		}
		bound = false;
		bind(new OfferSetupSource.Snapshot(rows));
		ctl.act(() -> source().save(rows));
	}

	List<OptionRow> shown()
	{
		return shown;
	}

	/** One option: hotkey box and source on the first line, modifier and Remove on the second. */
	private final class RowView extends Stack
	{
		RowView(int index, OptionRow row)
		{
			super(2, Theme.CARD);
			setBorder(new EmptyBorder(4, 6, 4, 6));
			JTextField key = new JTextField(OfferSetupModel.hotkeyLabel(row));
			key.setEditable(false);
			key.setFont(Theme.small());
			key.setColumns(6);
			key.setToolTipText("Click, then press this option's key (with Ctrl/Alt/Shift if you like). Backspace clears it.");
			key.getAccessibleContext().setAccessibleName("Hotkey of " + Option.displayName(row.getProperty()));
			key.addFocusListener(new FocusAdapter()
			{
				@Override
				public void focusGained(FocusEvent e)
				{
					key.setText("Press a key…");
				}

				@Override
				public void focusLost(FocusEvent e)
				{
					key.setText(OfferSetupModel.hotkeyLabel(row));
				}
			});
			key.addKeyListener(new KeyAdapter()
			{
				@Override
				public void keyPressed(KeyEvent e)
				{
					int code = e.getKeyCode();
					if (code == KeyEvent.VK_TAB)
					{
						return;
					}
					e.consume();
					if (code == KeyEvent.VK_ESCAPE)
					{
						key.transferFocus();
					}
					else if (code == KeyEvent.VK_BACK_SPACE || code == KeyEvent.VK_DELETE)
					{
						edit(OfferSetupModel.withHotkey(shown, index, null));
					}
					else
					{
						Hotkey h = Hotkey.of(e);
						if (h != null)
						{
							edit(OfferSetupModel.withHotkey(shown, index, h));
						}
					}
				}
			});

			MenuButton sourcePick = new MenuButton(Option.displayName(row.getProperty())).compact();
			for (String p : row.isQuantity() ? OfferSetupModel.QUANTITY_SOURCES : OfferSetupModel.PRICE_SOURCES)
			{
				sourcePick.option(Option.displayName(p), () -> edit(OfferSetupModel.withProperty(shown, index, p)));
			}
			sourcePick.setToolTipText("Where the value comes from");

			JTextField modifier = new JTextField(row.getModifier());
			modifier.setFont(Theme.small());
			modifier.setColumns(5);
			modifier.setToolTipText("+2, -5 or *0.9; Enter saves");
			modifier.getAccessibleContext().setAccessibleName("Modifier of " + Option.displayName(row.getProperty()));
			Runnable commit = () ->
			{
				String m = modifier.getText().trim();
				if (m.equals(row.getModifier()))
				{
					return;
				}
				String problem = OfferSetupModel.modifierProblem(m);
				if (problem != null)
				{
					modifier.setBorder(BorderFactory.createLineBorder(Theme.RED));
					modifier.setToolTipText(problem);
					nav.say("That modifier doesn't work: " + problem);
					return;
				}
				edit(OfferSetupModel.withModifier(shown, index, m));
			};
			modifier.addActionListener(e -> commit.run());
			modifier.addFocusListener(new FocusAdapter()
			{
				@Override
				public void focusLost(FocusEvent e)
				{
					commit.run();
				}
			});

			FlatButton remove = FlatButton.ghost("Remove", () -> edit(OfferSetupModel.remove(shown, index)));
			add(Ui.row(key, sourcePick, null, 6));
			add(Ui.row(modifier, null, remove, 6));
		}
	}
}
