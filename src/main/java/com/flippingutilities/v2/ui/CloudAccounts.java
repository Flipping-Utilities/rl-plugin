package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.Notice;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.sync.SyncV2Status;
import com.flippingutilities.v2.ui.model.CloudSnapshot;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import javax.swing.JCheckBox;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;

/** The accounts of this computer by name, a switch for each; then what isn't sent, and why. */
final class CloudAccounts extends Stack
{
	/** For an account that osrs.cloud doesn't have any more: why, and the way back. */
	private static final class Back
	{
		final Notice why = new Notice();
		final FlatButton again;

		Back(Runnable onAgain)
		{
			again = FlatButton.outline("Send again", onAgain);
			again.getAccessibleContext().setAccessibleDescription("Send everything of this account to osrs.cloud again");
		}
	}

	private final BiConsumer<String, Boolean> onSwitch;
	private final Consumer<String> onAgain;
	private final WrapText head;
	private final Stack rows = new Stack(0);
	private final WrapText off = WrapText.small("", Theme.LIGHT);
	private final WrapText linked = WrapText.small("", Theme.LIGHT);
	private final WrapText files = WrapText.small("", Theme.LIGHT);
	private final FlatButton renamed;
	private final JPanel filesRow;
	private final WrapText later = WrapText.small("Accounts you log in to later are synced too.", Theme.LIGHT);
	private final Map<String, JCheckBox> boxes = new LinkedHashMap<>();
	private final Map<String, Back> backs = new LinkedHashMap<>();
	private List<String> shown = new ArrayList<>();

	/**
	 * @param head      above the names, or null
	 * @param onRenamed to where one of the files that aren't sent is given to the account that is played
	 */
	CloudAccounts(String head, BiConsumer<String, Boolean> onSwitch, Consumer<String> onAgain, Runnable onRenamed)
	{
		super(4);
		this.onSwitch = onSwitch;
		this.onAgain = onAgain;
		this.head = head == null ? null : WrapText.small(head, Theme.LIGHT);
		if (head != null)
		{
			add(this.head);
		}
		add(rows);
		renamed = FlatButton.link("Renamed?", onRenamed);
		renamed.getAccessibleContext().setAccessibleDescription("Add the 1.x history of an old name to the account you play");
		filesRow = Ui.row(null, files, renamed, 6);
		with(off, linked, filesRow, later);
	}

	/** @param canBeMine whether there is an account that one of the unknown files can be given to */
	void bind(CloudSnapshot c, boolean canBeMine)
	{
		// the boxes stay while the accounts do: a refresh must not take the keyboard from one
		List<String> now = c.getAccounts().stream().map(a -> a.getId() + " " + a.getName()).collect(Collectors.toList());
		if (!now.equals(shown))
		{
			shown = now;
			rows.removeAll();
			boxes.clear();
			backs.clear();
			for (CloudSnapshot.Account a : c.getAccounts())
			{
				JCheckBox box = Ui.check(new JCheckBox(a.getName()));
				box.setForeground(Theme.TEXT);
				box.setBorder(new EmptyBorder(3, 0, 2, 0));
				box.getAccessibleContext().setAccessibleDescription("Sync this account with osrs.cloud");
				box.addActionListener(e -> onSwitch.accept(a.getId(), box.isSelected()));
				boxes.put(a.getId(), box);
				Back back = new Back(() -> onAgain.accept(a.getId()));
				backs.put(a.getId(), back);
				rows.with(box, back.why, back.again);
			}
		}
		for (CloudSnapshot.Account a : c.getAccounts())
		{
			JCheckBox box = boxes.get(a.getId());
			box.setSelected(a.isSynced());
			Back back = backs.get(a.getId());
			CloudSnapshot.Shared shared = a.getGone() == null ? c.getSharedWith().get(a.getId()) : null;
			boolean settled = shared != null && shared.getWhy() == SyncV2Status.Shared.Why.SYNCED;
			back.why.set(settled ? Glyph.INFO : Glyph.ALERT, settled ? Theme.LIGHT : Theme.WARN, shared != null ? words(shared)
				: a.getGone() == null ? staysOff(a) : a.getGone() == CloudSnapshot.Gone.REMOVED
				? "You removed it on osrs.cloud. Allow it there, then send it again." : "It isn't on osrs.cloud any more.");
			if (a.getGone() == null && back.again.isFocusOwner())
			{
				box.requestFocusInWindow();
			}
			back.again.setVisible(a.getGone() != null);
		}
		if (head != null)
		{
			head.setVisible(!c.getAccounts().isEmpty());
		}
		boolean allOn = c.getAccounts().stream().allMatch(CloudSnapshot.Account::isSynced);
		say(off, allOn ? null
			: "Off: this computer sends nothing more of it. Another one that has the account can still sync it.");
		int n = c.getLinkedWaiting();
		say(linked, n == 0 || allOn ? null : n == 1 ? "1 sale isn't sent: it was bought on an account that is off."
			: n + " sales aren't sent: they were bought on an account that is off.");
		int f = c.getUnknownFiles().size();
		say(files, f == 0 ? null : String.join(", ", c.getUnknownFiles())
			+ (f == 1 ? " isn't sent: whose it is isn't known until you log in to it." : " aren't sent: whose they are isn't known until you log in to them."));
		filesRow.setVisible(f > 0);
		renamed.setVisible(canBeMine);
		later.setVisible(!c.signedIn());
	}

	private static String staysOff(CloudSnapshot.Account a)
	{
		return a.isSynced() || a.getSameAs() == null ? null : "Went off by itself: " + a.getSameAs()
			+ " has the same 1.x history. If it has trades of its own, switch it on to send those. If not, you can delete it.";
	}

	/** Why 1.x trades that another one has too aren't sent as the account's, and what the player can do. */
	private static String words(CloudSnapshot.Shared s)
	{
		String x = s.getName();
		switch (s.getWhy())
		{
			case ASK:
				return x + " has the same 1.x trades, so neither sends them. Switch off or delete the account they aren't from. Then the other one sends them.";
			case ASK_OFF:
				return x + " is off and has the same 1.x trades, so they aren't sent. If they are from this account, delete " + x
					+ " here. If they are from " + x + ", switch this one off and that one on.";
			case FILE:
				return "The 1.x file " + x + " has the same trades, so they aren't sent. If " + x
					+ " is this account's old name, log in to this one and press Renamed? below. If not, log in to " + x + ".";
			case FAILED_ASK:
				return x + " has the same 1.x trades, but its history couldn't be added, so they aren't sent. If they are from this account, switch "
					+ x + " off.";
			case FAILED:
				return "Its 1.x trades that " + x + " has too are " + x + "'s. They are sent once " + x + "'s history could be added.";
			case CLOSED:
				return x + " has the same 1.x trades and can't be opened now. They wait until it can.";
			default:
				return "Its 1.x trades that " + x + " has too are synced as " + x + "'s.";
		}
	}

	private static void say(WrapText line, String words)
	{
		line.setVisible(words != null);
		line.rich(words == null ? "" : words);
	}

	/** The button of an account that is gone, else null. */
	FlatButton again(String accountId)
	{
		FlatButton b = backs.get(accountId).again;
		return b.isVisible() ? b : null;
	}

	Map<String, JCheckBox> boxes()
	{
		return boxes;
	}
}
