package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.model.AccountScope;
import java.awt.Component;
import javax.swing.JPopupMenu;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

/** The field for a starred item's GE search code: typing that code in the game's GE search lists the item. */
final class SearchCode
{
	private SearchCode()
	{
	}

	/** Opens it under {@code at}. Enter or Save keeps the code, Escape or a click elsewhere doesn't. */
	static void ask(Component at, SidebarController ctl, int itemId, String itemName)
	{
		AccountScope scope = ctl.scope();
		JPopupMenu menu = new JPopupMenu();
		JTextField field = new JTextField(ctl.sources().getActions().searchCode(scope, itemId), 10);
		field.setFont(Theme.small());
		field.getAccessibleContext().setAccessibleName("GE search code");
		Runnable save = () ->
		{
			String code = field.getText();
			menu.setVisible(false);
			ctl.act(() -> ctl.sources().getActions().setSearchCode(scope, itemId, itemName, code));
		};
		field.addActionListener(e -> save.run());
		Stack box = new Stack(4);
		box.setBorder(new EmptyBorder(6, 6, 6, 6));
		box.add(Txt.small("Type this in the GE search to list it", Theme.LIGHT));
		box.add(field);
		box.add(FlatButton.primary("Save", save));
		menu.add(box);
		menu.show(at, 10, 30);
		SwingUtilities.invokeLater(() ->
		{
			field.requestFocusInWindow();
			field.selectAll();
		});
	}
}
