package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.CloudSnapshot;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import javax.swing.JCheckBox;
import javax.swing.border.EmptyBorder;

/** The accounts of this computer by name, a switch for each; then what isn't sent, and why. */
final class CloudAccounts extends Stack
{
	private final BiConsumer<String, Boolean> onSwitch;
	private final WrapText head;
	private final Stack rows = new Stack(0);
	private final WrapText off = WrapText.small("", Theme.LIGHT);
	private final WrapText linked = WrapText.small("", Theme.LIGHT);
	private final WrapText files = WrapText.small("", Theme.LIGHT);
	private final WrapText later = WrapText.small("Accounts you log in to later are synced too.", Theme.LIGHT);
	private final Map<String, JCheckBox> boxes = new LinkedHashMap<>();
	private List<String> shown = new ArrayList<>();

	/** @param head above the names, or null */
	CloudAccounts(String head, BiConsumer<String, Boolean> onSwitch)
	{
		super(4);
		this.onSwitch = onSwitch;
		this.head = head == null ? null : WrapText.small(head, Theme.LIGHT);
		if (head != null)
		{
			add(this.head);
		}
		add(rows);
		with(off, linked, files, later);
	}

	void bind(CloudSnapshot c)
	{
		// the boxes stay while the accounts do: a refresh must not take the keyboard from one
		List<String> now = c.getAccounts().stream().map(a -> a.getId() + " " + a.getName()).collect(Collectors.toList());
		if (!now.equals(shown))
		{
			shown = now;
			rows.removeAll();
			boxes.clear();
			for (CloudSnapshot.Account a : c.getAccounts())
			{
				JCheckBox box = Ui.check(new JCheckBox(a.getName()));
				box.setForeground(Theme.TEXT);
				box.setBorder(new EmptyBorder(3, 0, 2, 0));
				box.getAccessibleContext().setAccessibleDescription("Sync this account with osrs.cloud");
				box.addActionListener(e -> onSwitch.accept(a.getId(), box.isSelected()));
				boxes.put(a.getId(), box);
				rows.add(box);
			}
		}
		c.getAccounts().forEach(a -> boxes.get(a.getId()).setSelected(a.isSynced()));
		if (head != null)
		{
			head.setVisible(!c.getAccounts().isEmpty());
		}
		say(off, c.getAccounts().stream().allMatch(CloudSnapshot.Account::isSynced) ? null
			: "Off: this computer sends nothing more of it. Another one that has the account can still sync it.");
		int n = c.getLinkedWaiting();
		say(linked, n == 0 ? null : n == 1 ? "1 sale isn't sent: it was bought on an account that is off."
			: n + " sales aren't sent: they were bought on an account that is off.");
		int f = c.getUnknownFiles().size();
		say(files, f == 0 ? null : String.join(", ", c.getUnknownFiles())
			+ (f == 1 ? " isn't sent: whose it is isn't known until you log in to it." : " aren't sent: whose they are isn't known until you log in to them."));
		later.setVisible(!c.signedIn());
	}

	private static void say(WrapText line, String words)
	{
		line.setVisible(words != null);
		line.rich(words == null ? "" : words);
	}

	Map<String, JCheckBox> boxes()
	{
		return boxes;
	}
}
