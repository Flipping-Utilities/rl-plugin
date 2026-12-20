package com.flippingutilities.v2.data.ui;

import com.flippingutilities.v2.data.AnonymisedHistoryExport;
import com.flippingutilities.v2.data.DataModel;
import com.flippingutilities.v2.data.DataModel.Account;
import com.flippingutilities.v2.data.DataModel.Group;
import com.flippingutilities.v2.data.DataModel.GroupPreview;
import com.flippingutilities.v2.data.DataModel.Migration;
import com.flippingutilities.v2.data.DataModel.Rule;
import com.flippingutilities.v2.data.DataModel.V1File;
import com.flippingutilities.v2.data.DataPeriod;
import com.flippingutilities.v2.data.HistoryCsv;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.io.BufferedWriter;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.ScrollPaneConstants;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;
import net.runelite.client.util.LinkBrowser;

/**
 * The in-plugin Data screen (W9 A2/A6), per account: upgrade state with Redo setup…, the 1.x file's status, account
 * groups, standing rules, export/import, delete account, and About (the community links that used to sit in the
 * header). It replaces the 1.x SettingsPanel; the W5 sidebar hosts it from its menu, the classic sidebar from the
 * header's gear.
 *
 * <p>Interaction rules from the UX direction: no confirm dialog except account deletion (which offers an export
 * first); results show in the sidebar's toast, pinned to the bottom; long work runs on {@code background}, never the EDT.
 * Each section is a card that folds: its header always shows the section's status ("Upgrade to 2.0 · waiting for
 * your OK"), and only sections that need attention start open.
 */
@Slf4j
public class DataScreen extends JPanel
{
	static final String DISCORD = "https://discord.gg/GDqVgMH26s";
	static final String GITHUB = "https://github.com/Flipping-Utilities/rl-plugin";
	static final String TWITTER = "https://twitter.com/flippingutils";
	static final String WEBSITE = "https://prices.osrs.cloud";
	private static final int INNER = DataUi.WIDTH - 2 * DataUi.PAD - 2 * DataUi.PAD;
	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

	private final DataModel model;
	private final Executor background;
	private final Runnable onBack;
	private final JPanel content = DataUi.stack(DataUi.BG);
	private final JComboBox<Account> accountBox = new JComboBox<>();
	private Account selected;
	private String toast;
	private boolean toastError;
	private HistoryCsv.Kind csvKind = HistoryCsv.Kind.TRADES;
	private DataPeriod csvPeriod = DataPeriod.THIS_MONTH;
	private GroupPreview pendingPreview;
	private String pendingGroup;
	private boolean busy;
	/** Sections the user opened or closed, by title; the rest follow {@link #needsAttention}. */
	private final java.util.Map<String, Boolean> open = new java.util.HashMap<>();
	private final com.flippingutilities.v2.ui.components.Toast toastView = new com.flippingutilities.v2.ui.components.Toast();

	/**
	 * @param onBack shows a "< Back" header when not null
	 */
	public DataScreen(DataModel model, Executor background, Runnable onBack)
	{
		super(new BorderLayout());
		this.model = model;
		this.background = background;
		this.onBack = onBack;
		setBackground(DataUi.BG);
		content.setBorder(new EmptyBorder(4, DataUi.PAD, 10, DataUi.PAD));

		accountBox.setFont(DataUi.small());
		accountBox.setFocusable(false);
		accountBox.setRenderer(new DefaultListCellRenderer()
		{
			@Override
			public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean sel, boolean focus)
			{
				JLabel l = (JLabel) super.getListCellRendererComponent(list, value, index, sel, focus);
				if (value instanceof Account)
				{
					Account a = (Account) value;
					l.setText(a.name + (a.loggedIn ? "  (logged in)" : ""));
					l.setToolTipText(a.formerNames.isEmpty() ? null : "Also known as " + String.join(", ", a.formerNames));
				}
				return l;
			}
		});
		accountBox.addActionListener(e -> {
			Object item = accountBox.getSelectedItem();
			if (item instanceof Account && item != selected)
			{
				selected = (Account) item;
				pendingPreview = null;
				toast = null;
				toastView.hideToast();
				rebuildContent();
			}
		});

		JPanel wrapper = new JPanel(new BorderLayout());
		wrapper.setBackground(DataUi.BG);
		wrapper.add(content, BorderLayout.NORTH);
		JScrollPane scroll = new JScrollPane(wrapper, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
			ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
		scroll.setBorder(null);
		scroll.getVerticalScrollBar().setUnitIncrement(16);
		add(scroll, BorderLayout.CENTER);
		JPanel toastHolder = new JPanel(new BorderLayout());
		toastHolder.setBackground(DataUi.BG);
		toastHolder.setBorder(new EmptyBorder(0, DataUi.PAD, DataUi.PAD, DataUi.PAD));
		toastHolder.add(toastView, BorderLayout.CENTER);
		add(toastHolder, BorderLayout.SOUTH);
		rebuild();
	}

	/** Re-reads the accounts and redraws (call on the EDT, e.g. when the screen is shown or accounts change). */
	public void rebuild()
	{
		List<Account> accounts = model.accounts();
		Account keep = selected;
		selected = null;
		accountBox.removeAllItems();
		Account pick = null;
		for (Account a : accounts)
		{
			accountBox.addItem(a);
			if (keep != null && a.key.equals(keep.key))
			{
				pick = a;
			}
		}
		if (pick == null && !accounts.isEmpty())
		{
			pick = accounts.stream().filter(a -> a.loggedIn).findFirst().orElse(accounts.get(0));
		}
		selected = pick;
		if (pick != null)
		{
			accountBox.setSelectedItem(pick);
		}
		rebuildContent();
	}

	private void rebuildContent()
	{
		content.removeAll();
		if (onBack != null)
		{
			DataUi.Button back = DataUi.button("< Back", DataUi.Style.LINK).onClick(onBack);
			JPanel head = new JPanel(new BorderLayout());
			head.setOpaque(false);
			head.add(back, BorderLayout.WEST);
			JLabel title = DataUi.label("Data", DataUi.bold(), DataUi.TEXT);
			title.setHorizontalAlignment(JLabel.CENTER);
			head.add(title, BorderLayout.CENTER);
			head.setBorder(new EmptyBorder(2, 0, 4, 0));
			content.add(DataUi.fill(head));
		}
		if (selected == null)
		{
			content.add(DataUi.text("No account has trades on this computer yet. Your accounts show up here after"
				+ " your first trade.", DataUi.LIGHT, INNER + 2 * DataUi.PAD));
			content.add(about());
			refresh();
			return;
		}
		accountBox.setPreferredSize(new Dimension(DataUi.WIDTH - 2 * DataUi.PAD, 24));
		content.add(DataUi.fill(accountBox));
		if (toast != null && !toast.equals(toastView.isVisible() ? toastView.text() : null))
		{
			toastView.show(toast, !toastError, null);
		}
		content.add(upgrade());
		content.add(v1File());
		content.add(groups());
		content.add(rules());
		content.add(exports());
		content.add(delete());
		content.add(about());
		refresh();
	}

	private void refresh()
	{
		content.revalidate();
		content.repaint();
	}

	// ------------------------------------------------------------------ sections

	private JPanel block(String title, JPanel card)
	{
		return block(title, null, DataUi.LIGHT, false, card);
	}

	/**
	 * A folding section: "Title · status ›". Starts open when {@code attention} (something to decide or a problem), and
	 * remembers what the user toggled while the screen lives.
	 */
	private JPanel block(String title, String status, Color statusColor, boolean attention, JPanel card)
	{
		boolean isOpen = open.getOrDefault(title, attention);
		JPanel p = DataUi.stack(null);
		p.add(DataUi.foldHeader(title, status, statusColor, isOpen, () ->
		{
			open.put(title, !isOpen);
			rebuildContent();
		}));
		if (isOpen)
		{
			p.add(DataUi.fill(card));
		}
		if (attention)
		{
			// the one thing to decide stands out: an amber edge down the section (amber = needs a look), so it never
			// reads as one more card among export and help blocks
			p.setBorder(javax.swing.BorderFactory.createMatteBorder(0, 3, 0, 0, DataUi.YELLOW));
		}
		return DataUi.left(p);
	}

	private JPanel upgrade()
	{
		Migration m = model.migration(selected);
		JPanel card = DataUi.card();
		switch (m.state)
		{
			case WAITING_FOR_CONFIRMATION:
				// the header already says "review and confirm": the card leads with the numbers, then the button
				card.add(DataUi.label(m.choice != null ? m.choice : "Upgraded", DataUi.regular(), DataUi.TEXT));
				break;
			case CONFIRMED:
				card.add(DataUi.label(m.choice != null ? m.choice : "Upgraded", DataUi.regular(), DataUi.TEXT));
				break;
			case IN_PROGRESS:
				card.add(DataUi.label("Building the ledger…", DataUi.regular(), DataUi.TEXT));
				card.add(DataUi.text("Your stats stay on 1.x until it is done.", DataUi.LIGHT, INNER));
				break;
			case NEEDS_SETUP:
				card.add(DataUi.label("Ready to set up", DataUi.regular(), DataUi.TEXT));
				card.add(DataUi.text("This history is large, so you pick how 2.0 counts it: open \"Set up\" on the"
					+ " sidebar card. Until then your stats stay on 1.x.", DataUi.LIGHT, INNER));
				break;
			case FAILED:
				card.add(DataUi.label("Couldn't finish", DataUi.regular(), DataUi.RED));
				card.add(DataUi.text("Your stats stay on 1.x and nothing is lost. Retry from the sidebar card.", DataUi.LIGHT,
					INNER));
				break;
			default:
				card.add(DataUi.label("Not upgraded yet", DataUi.regular(), DataUi.TEXT));
				card.add(DataUi.text("This build still keeps your history in the 1.x file. The upgrade comes with the"
					+ " 2.0 storage.", DataUi.LIGHT, INNER));
		}
		if (m.detail != null)
		{
			card.add(DataUi.text(m.detail, DataUi.TEXT, INNER));
		}
		if (m.state == Migration.State.WAITING_FOR_CONFIRMATION)
		{
			card.add(DataUi.gap(6));
			card.add(DataUi.fill(DataUi.button("Looks right, switch to 2.0", DataUi.Style.PRIMARY)
				.disabled(model.confirmUpgradeUnavailableReason(selected))
				.onClick(() -> run(() -> model.confirmUpgrade(selected), "Switched to 2.0. The 1.x file is no longer updated", true))));
			card.add(DataUi.gap(2));
			card.add(DataUi.text("Until then 1.x stays updated. To go back later, turn it on again under 1.x file.",
				DataUi.DIM, INNER));
		}
		card.add(DataUi.gap(4));
		card.add(DataUi.button("Redo setup…", DataUi.Style.NORMAL)
			.disabled(m.canRedo ? null : "Available once this account has been upgraded")
			.onClick(() -> run(() -> model.redoSetup(selected), null)));
		String status;
		Color color;
		switch (m.state)
		{
			case WAITING_FOR_CONFIRMATION:
				status = "review and confirm";
				color = DataUi.YELLOW;
				break;
			case CONFIRMED:
				status = "done";
				color = DataUi.LIGHT;
				break;
			case IN_PROGRESS:
				status = "building…";
				color = DataUi.BLUE;
				break;
			case NEEDS_SETUP:
				status = "ready to set up";
				color = DataUi.YELLOW;
				break;
			case FAILED:
				status = "couldn't finish";
				color = DataUi.RED;
				break;
			default:
				status = "not yet";
				color = DataUi.LIGHT;
		}
		boolean attention = m.state == Migration.State.WAITING_FOR_CONFIRMATION || m.state == Migration.State.NEEDS_SETUP
			|| m.state == Migration.State.FAILED;
		return block("Upgrade to 2.0", status, color, attention, card);
	}

	private JPanel v1File()
	{
		V1File f = model.v1File(selected);
		JPanel card = DataUi.card();
		card.add(DataUi.kv("File", f.fileName, DataUi.TEXT));
		switch (f.state)
		{
			// the status is in the section header; the card says what it means
			case DUAL_WRITE:
				card.add(DataUi.text("Kept up to date until you switch to 2.0 (above), so 1.x still works on this account.", DataUi.LIGHT, INNER));
				break;
			case STOPPED:
				if (f.stoppedAt != null)
				{
					card.add(DataUi.text("Since " + day(f.stoppedAt) + ", when you confirmed the upgrade. 1.x would show"
						+ " the history up to that day.", DataUi.LIGHT, INNER));
				}
				card.add(DataUi.gap(4));
				card.add(DataUi.button("Keep it updated again", DataUi.Style.NORMAL)
					.disabled(model.keepV1UpdatedUnavailableReason(selected))
					.onClick(() -> run(() -> model.keepV1Updated(selected), "The 1.x file is kept up to date again")));
				break;
			default:
				card.add(DataUi.text("The only copy of this account's history in this build.", DataUi.LIGHT, INNER));
		}
		if (f.lastWritten != null && f.lastWritten.getEpochSecond() > 0)
		{
			card.add(DataUi.kv("Last saved", day(f.lastWritten), DataUi.LIGHT));
		}
		String status = f.state == V1File.State.DUAL_WRITE ? "kept up to date" : f.state == V1File.State.STOPPED ? "no longer written" : "in use";
		return block("1.x file", status, DataUi.LIGHT, false, card);
	}

	private JPanel groups()
	{
		List<Group> groups = model.groups();
		JPanel card = DataUi.card();
		card.add(DataUi.text("Grouped accounts share holdings: an alt's buy can count for the main's sale. One group per"
			+ " account.", DataUi.LIGHT, INNER));
		card.add(DataUi.gap(4));

		JComboBox<Object> box = new JComboBox<>();
		box.setFont(DataUi.small());
		box.setFocusable(false);
		box.addItem("No group");
		String current = null;
		for (Group g : groups)
		{
			box.addItem(new GroupItem(g));
			if (g.memberKeys.contains(selected.key))
			{
				current = g.id;
				box.setSelectedIndex(box.getItemCount() - 1);
			}
		}
		if (pendingPreview != null)
		{
			// show the choice being previewed, not the saved one, so the combo and the preview agree
			for (int i = 0; i < box.getItemCount(); i++)
			{
				Object it = box.getItemAt(i);
				String id = it instanceof GroupItem ? ((GroupItem) it).group.id : null;
				if (java.util.Objects.equals(id, pendingGroup))
				{
					box.setSelectedIndex(i);
				}
			}
		}
		boolean canChange = !groups.isEmpty();
		box.setEnabled(canChange && !busy);
		box.setToolTipText(canChange ? null : "Groups come with the 2.0 storage");
		String before = current;
		box.addActionListener(e -> {
			Object item = box.getSelectedItem();
			String target = item instanceof GroupItem ? ((GroupItem) item).group.id : null;
			if (java.util.Objects.equals(target, before))
			{
				pendingPreview = null;
				return;
			}
			pendingGroup = target;
			runResult(() -> model.previewGroupChange(selected, target), preview -> {
				pendingPreview = preview;
				rebuildContent();
			});
		});
		box.setPreferredSize(new Dimension(INNER, 22));
		card.add(DataUi.fill(box));

		// the members of the group shown in the box: the saved one, or while a change is pending the target, with this
		// account marked as joining (moving to "No group" lists nothing)
		for (Group g : groups)
		{
			boolean target = pendingPreview != null ? g.id.equals(pendingGroup) : g.memberKeys.contains(selected.key);
			boolean joining = pendingPreview != null && target && !g.memberKeys.contains(selected.key);
			int count = g.memberKeys.size() + (joining ? 1 : 0);
			if (target && count > 1)
			{
				// one member per line: a list never truncates a name ("Alt of Novi...")
				card.add(DataUi.gap(3));
				card.add(DataUi.text(count + " accounts in " + g.name, DataUi.DIM, INNER));
				for (String name : names(g))
				{
					card.add(DataUi.text("· " + name, DataUi.TEXT, INNER));
				}
				if (joining)
				{
					card.add(DataUi.text("· " + selected.name + " (joining)", DataUi.YELLOW, INNER));
				}
			}
		}
		if (pendingPreview != null)
		{
			card.add(DataUi.gap(4));
			JPanel preview = DataUi.card(DataUi.BANNER_BG, DataUi.BANNER_EDGE);
			preview.add(DataUi.label("Not applied yet", DataUi.small(), DataUi.YELLOW));
			preview.add(DataUi.text(pendingPreview.summary, DataUi.TEXT, INNER - 12));
			if (pendingPreview.available)
			{
				JPanel buttons = DataUi.row(null, 4);
				buttons.add(DataUi.button("Apply", DataUi.Style.PRIMARY).onClick(() -> {
					String target = pendingGroup;
					pendingPreview = null;
					run(() -> model.applyGroupChange(selected, target), "Group changed. Undo it from Changes.");
				}));
				buttons.add(DataUi.button("Cancel", DataUi.Style.NORMAL).onClick(() -> {
					pendingPreview = null;
					rebuildContent();
				}));
				preview.add(DataUi.gap(3));
				preview.add(DataUi.left(buttons));
			}
			card.add(DataUi.fill(preview));
		}
		String groupStatus = "no group";
		for (Group g : groups)
		{
			if (g.memberKeys.contains(selected.key))
			{
				groupStatus = g.name + " (" + g.memberKeys.size() + ")";
			}
		}
		if (pendingPreview != null)
		{
			groupStatus = "change pending";
		}
		return block("Account group", groupStatus, pendingPreview != null ? DataUi.YELLOW : DataUi.LIGHT, pendingPreview != null, card);
	}

	private List<String> names(Group g)
	{
		List<String> out = new java.util.ArrayList<>();
		for (String key : g.memberKeys)
		{
			String name = key;
			for (Account a : model.accounts())
			{
				if (a.key.equals(key))
				{
					name = a.name;
				}
			}
			out.add(name + (key.equals(selected.key) ? " (this account)" : ""));
		}
		return out;
	}

	private JPanel rules()
	{
		List<Rule> rules = model.rules(selected);
		JPanel card = DataUi.card();
		if (rules.isEmpty())
		{
			card.add(DataUi.text("No standing rules. When you fix something in Unresolved and pick \"from now on\","
				+ " the rule shows up here.", DataUi.LIGHT, INNER));
		}
		for (Rule r : rules)
		{
			// the rule gets the full width; its date and "Turn off" go on the line under it
			JPanel line = DataUi.stack(null);
			line.add(DataUi.text(r.text, DataUi.TEXT, INNER));
			JPanel meta = new JPanel(new BorderLayout(4, 0));
			meta.setOpaque(false);
			meta.add(DataUi.label(r.since != null ? "since " + day(r.since) : "", DataUi.small(), DataUi.DIM), BorderLayout.WEST);
			meta.add(DataUi.button("Turn off", DataUi.Style.LINK)
				.onClick(() -> run(() -> model.turnOffRule(selected, r), "Rule turned off for new trades.")), BorderLayout.EAST);
			line.add(DataUi.fill(meta));
			line.setBorder(new EmptyBorder(1, 0, 4, 0));
			card.add(DataUi.fill(line));
		}
		if (!rules.isEmpty())
		{
			card.add(DataUi.text("Turning one off keeps what it already changed (undo that from the item's Changes).",
				DataUi.DIM, INNER));
		}
		return block("Standing rules", rules.isEmpty() ? "none" : rules.size() == 1 ? "1 rule" : rules.size() + " rules", DataUi.LIGHT, false, card);
	}

	private JPanel exports()
	{
		JPanel card = DataUi.card();
		HistoryCsv csv = model.csv();

		card.add(DataUi.subhead("Spreadsheet (CSV)"));
		JPanel pick = new JPanel(new BorderLayout(4, 0));
		pick.setOpaque(false);
		JComboBox<HistoryCsv.Kind> kind = new JComboBox<>(HistoryCsv.Kind.values());
		kind.setFont(DataUi.small());
		kind.setFocusable(false);
		kind.setSelectedItem(csvKind);
		kind.setRenderer(new DefaultListCellRenderer()
		{
			@Override
			public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean sel, boolean focus)
			{
				JLabel l = (JLabel) super.getListCellRendererComponent(list, value, index, sel, focus);
				String why = value instanceof HistoryCsv.Kind ? csv.unavailableReason((HistoryCsv.Kind) value) : null;
				if (why != null)
				{
					l.setForeground(DataUi.DIM);
					l.setToolTipText(why);
				}
				return l;
			}
		});
		kind.addActionListener(e -> {
			csvKind = (HistoryCsv.Kind) kind.getSelectedItem();
			rebuildContent();
		});
		kind.setPreferredSize(new Dimension(98, 22));
		JComboBox<DataPeriod> period = new JComboBox<>(DataPeriod.values());
		period.setFont(DataUi.small());
		period.setFocusable(false);
		period.setSelectedItem(csvPeriod);
		period.addActionListener(e -> csvPeriod = (DataPeriod) period.getSelectedItem());
		period.setPreferredSize(new Dimension(INNER - 98 - 4, 22));
		pick.add(kind, BorderLayout.WEST);
		pick.add(period, BorderLayout.CENTER);
		card.add(DataUi.fill(pick));
		card.add(DataUi.gap(3));
		String why = csv.unavailableReason(csvKind);
		card.add(DataUi.button("Export CSV…", DataUi.Style.NORMAL).disabled(why).onClick(this::exportCsv));
		if (why != null)
		{
			card.add(DataUi.text(why, DataUi.DIM, INNER));
		}

		card.add(DataUi.gap(8));
		card.add(DataUi.subhead("Backup"));
		card.add(DataUi.text("This account in one file: a copy, or a move to another computer. Restore skips what's"
			+ " already there.", DataUi.LIGHT, INNER));
		card.add(DataUi.gap(3));
		String backupWhy = model.backupUnavailableReason(selected);
		JPanel backup = DataUi.row(null, 4);
		backup.add(DataUi.button("Back up…", DataUi.Style.NORMAL).disabled(backupWhy).onClick(this::backup));
		backup.add(DataUi.button("Restore…", DataUi.Style.NORMAL).disabled(backupWhy).onClick(this::restore));
		card.add(DataUi.left(backup));
		if (backupWhy != null)
		{
			card.add(DataUi.text(backupWhy, DataUi.DIM, INNER));
		}

		card.add(DataUi.gap(8));
		card.add(DataUi.subhead("Trades the plugin missed"));
		card.add(DataUi.text("Open the GE History tab in game: missing trades come ticked, ready to add. Nothing is"
			+ " added twice.", DataUi.LIGHT, INNER));
		return block("Export & backup", "CSV, backup", DataUi.LIGHT, false, card);
	}

	private JPanel delete()
	{
		JPanel card = DataUi.card();
		card.add(DataUi.text("Removes this account's history from this computer (not from osrs.cloud).", DataUi.LIGHT, INNER));
		card.add(DataUi.gap(3));
		String why = model.deleteBlockedReason(selected);
		card.add(DataUi.button("Delete " + selected.name + "…", DataUi.Style.WARN).disabled(why).onClick(this::confirmDelete));
		if (why != null)
		{
			card.add(DataUi.text(why, DataUi.DIM, INNER));
		}
		return block("Delete account", why == null ? null : "not available", DataUi.LIGHT, false, card);
	}

	private JPanel about()
	{
		JPanel card = DataUi.card();
		card.add(DataUi.kv("Flipping Utilities", model.buildLabel(), DataUi.TEXT));
		card.add(DataUi.gap(4));
		JPanel links = DataUi.row(null, 10);
		links.add(DataUi.button("Discord", DataUi.Style.LINK).onClick(() -> LinkBrowser.browse(DISCORD)));
		links.add(DataUi.button("GitHub", DataUi.Style.LINK).onClick(() -> LinkBrowser.browse(GITHUB)));
		links.add(DataUi.button("Twitter", DataUi.Style.LINK).onClick(() -> LinkBrowser.browse(TWITTER)));
		links.add(DataUi.button("Website", DataUi.Style.LINK).onClick(() -> LinkBrowser.browse(WEBSITE)));
		card.add(DataUi.left(links));
		card.add(DataUi.gap(3));
		card.add(DataUi.text("Settings are in RuneLite's configuration panel, under Flipping Utilities.", DataUi.DIM, INNER));
		if (selected != null)
		{
			card.add(DataUi.gap(8));
			card.add(DataUi.subhead("Help test 2.0"));
			card.add(DataUi.text("Every account in one anonymised file (no names) to send to the developers.", DataUi.LIGHT, INNER));
			card.add(DataUi.gap(3));
			card.add(DataUi.button("Export my history…", DataUi.Style.NORMAL).onClick(this::exportAnonymised));
		}
		return block("About", model.buildLabel(), DataUi.LIGHT, false, card);
	}

	// ------------------------------------------------------------------ actions

	private void exportCsv()
	{
		Account account = selected;
		HistoryCsv.Kind kind = csvKind;
		DataPeriod period = csvPeriod;
		Filepath file = chooseSave(account.name + "-" + kind.slug() + "-" + period.slug() + ".csv", "CSV", "csv");
		if (file == null)
		{
			return;
		}
		runResult(() -> {
			try (BufferedWriter out = file.openBufferedWriter())
			{
				return model.csv().write(kind, account.name, period.range(Instant.now(), ZoneId.systemDefault()), out);
			}
		}, rows -> showToast("Saved " + rows + " " + kind.toString().toLowerCase(Locale.ENGLISH) + " to "
			+ file.getFileName() + ".", false));
	}

	private void backup()
	{
		Account account = selected;
		Filepath file = chooseSave(account.name + "-backup.jsonl", "Backup", "jsonl");
		if (file != null)
		{
			run(() -> model.backup(account, file), "Backed up to " + file.getFileName() + ".");
		}
	}

	private void restore()
	{
		Account account = selected;
		List<Filepath> picked = new Filepath.Chooser().setIsOpen().setAcceptsFiles()
			.addExtensionFilter("Backup", "jsonl", "gz").showDialog(this);
		if (picked == null || picked.isEmpty())
		{
			return;
		}
		Filepath file = picked.get(0);
		// the whole file is checked first and what the restore does is shown before anything changes (review M14)
		runResult(() -> {
			String p = model.restorePreview(account, file);
			return p == null ? "" : p;
		}, preview -> {
			if (!preview.isEmpty())
			{
				String[] options = {"Restore", "Cancel"};
				int choice = JOptionPane.showOptionDialog(this, preview, "Restore " + account.name,
					JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE, null, options, options[1]);
				if (choice != 0)
				{
					return;
				}
			}
			runResult(() -> model.restore(account, file), r -> {
				toast = "Restored " + r.added + " records" + (r.alreadyThere > 0 ? " (" + r.alreadyThere
					+ " already there)" : "") + (r.rejected > 0 ? "; " + r.rejected + " unreadable" : "") + ".";
				toastError = false;
				rebuild();
			});
		});
	}

	private void exportAnonymised()
	{
		Filepath file = chooseSave("flipping-history-anonymised.jsonl", "Anonymised history", "jsonl");
		if (file == null)
		{
			return;
		}
		runResult(() -> model.exportAnonymised(file), (AnonymisedHistoryExport.Summary s) -> showToast("Saved "
			+ s.accounts + " account" + (s.accounts == 1 ? "" : "s") + " (" + s.items + " items) to " + file.getFileName()
			+ (s.failedAccounts > 0 ? "; " + s.failedAccounts + " couldn't be read" : "") + ".", false));
	}

	/** The only confirm dialog of the plugin (UX rule): deleting history, with an export offered first. */
	private void confirmDelete()
	{
		Account account = selected;
		String[] options = {"Export first…", "Delete", "Cancel"};
		int choice = JOptionPane.showOptionDialog(this,
			"Delete " + account.name + "'s history from this computer?\nThis can't be undone. Export it first to keep a copy.",
			"Delete account", JOptionPane.YES_NO_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE, null, options, options[0]);
		if (choice == 1)
		{
			run(() -> model.delete(account), "Deleted " + account.name + ".", true);
		}
		else if (choice == 0)
		{
			exportThenDelete(account);
		}
	}

	private void exportThenDelete(Account account)
	{
		// a copy that restores everything (review M14): the 2.0 backup, or the 1.x file itself (a CSV can't be restored)
		boolean backup = model.backupUnavailableReason(account) == null;
		Filepath file = backup
			? chooseSave(account.name + "-backup.jsonl", "Backup", "jsonl")
			: chooseSave(account.name + "-backup.json", "Flipping Utilities file", "json");
		if (file == null)
		{
			return;
		}
		run(() -> {
			if (backup)
			{
				model.backup(account, file);
			}
			else
			{
				model.copyV1File(account, file);
			}
			model.delete(account);
		}, "Saved " + file.getFileName() + ", then deleted " + account.name + ".", true);
	}

	private Filepath chooseSave(String name, String filterName, String extension)
	{
		List<Filepath> picked = new Filepath.Chooser().setIsSave().setAcceptsFiles().setFileName(name)
			.addExtensionFilter(filterName, extension).setDefaultExtension(extension).showDialog(this);
		return picked == null || picked.isEmpty() ? null : picked.get(0);
	}

	private interface Work
	{
		void run() throws Exception;
	}

	private interface Result<T>
	{
		T get() throws Exception;
	}

	private void run(Work work, String done)
	{
		run(work, done, false);
	}

	private void run(Work work, String done, boolean accountsChanged)
	{
		runResult(() -> {
			work.run();
			return Boolean.TRUE;
		}, ok -> {
			if (accountsChanged)
			{
				toast = done;
				toastError = false;
				rebuild();
			}
			else if (done != null)
			{
				showToast(done, false);
			}
		});
	}

	private <T> void runResult(Result<T> work, Consumer<T> onDone)
	{
		busy = true;
		background.execute(() -> {
			try
			{
				T value = work.get();
				SwingUtilities.invokeLater(() -> {
					busy = false;
					onDone.accept(value);
				});
			}
			catch (Exception | LinkageError e)
			{
				log.warn("data screen action failed", e);
				String message = e.getMessage() != null ? e.getMessage() : e.toString();
				SwingUtilities.invokeLater(() -> {
					busy = false;
					showToast(message, true);
				});
			}
		});
	}

	private void showToast(String message, boolean error)
	{
		toast = message;
		toastError = error;
		rebuildContent();
	}

	private static String day(Instant t)
	{
		return DAY.format(t.atZone(ZoneId.systemDefault()));
	}

	private static final class GroupItem
	{
		final Group group;

		GroupItem(Group group)
		{
			this.group = group;
		}

		@Override
		public String toString()
		{
			return group.name;
		}
	}

	/** For renders: opens every section. */
	void openAllForPreview()
	{
		for (String t : new String[]{"Upgrade to 2.0", "1.x file", "Account group", "Standing rules", "Export & backup", "Delete account", "About"})
		{
			open.put(t, true);
		}
		rebuildContent();
	}

	/** For renders and tests: shows a toast as if an action had finished. */
	void showToastForPreview(String message, boolean error)
	{
		showToast(message, error);
	}

	/** For renders and tests: shows a group preview as if one had been computed. */
	void showGroupPreviewForPreview(String groupId, GroupPreview preview)
	{
		pendingGroup = groupId;
		pendingPreview = preview;
		rebuildContent();
	}
}
