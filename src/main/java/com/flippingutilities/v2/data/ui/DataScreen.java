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
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Theme;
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
 * The in-plugin Data screen (W9 A2/A6), per account: upgrade state with Review…, the 1.x file's status, account
 * groups, standing rules, export/import, delete account, and About (the community links that used to sit in the
 * header). It replaces the 1.x SettingsPanel; the sidebar opens it from its menu.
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
	private static final int INNER = DataLayout.WIDTH - 2 * DataLayout.PAD - 2 * DataLayout.PAD;
	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

	private final DataModel model;
	private final Executor background;
	private final Runnable onBack;
	private final JPanel content = DataLayout.stack(Theme.BG);
	private final JComboBox<Account> accountBox = new JComboBox<>();
	private Account selected;
	private String toast;
	private boolean toastError;
	private HistoryCsv.Kind csvKind = HistoryCsv.Kind.TRADES;
	private DataPeriod csvPeriod = DataPeriod.THIS_MONTH;
	private GroupPreview pendingPreview;
	private String pendingGroup;
	private boolean busy;
	/**
	 * The 1.x file's status per account key. For an upgraded account it asks the ledger (a blocking read), so it is
	 * read on {@code background} and the section says "checking…" until it lands; a stale entry stays on screen while
	 * it is read again. EDT only.
	 */
	private final java.util.Map<String, V1File> v1Files = new java.util.HashMap<>();
	private final java.util.Map<String, String> v1Errors = new java.util.HashMap<>();
	private final java.util.Set<String> v1Reading = new java.util.HashSet<>();
	private final java.util.Set<String> v1Stale = new java.util.HashSet<>();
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
		setBackground(Theme.BG);
		content.setBorder(new EmptyBorder(4, DataLayout.PAD, 10, DataLayout.PAD));

		accountBox.setFont(Theme.small());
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
		wrapper.setBackground(Theme.BG);
		wrapper.add(content, BorderLayout.NORTH);
		JScrollPane scroll = new JScrollPane(wrapper, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
			ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
		scroll.setBorder(null);
		scroll.getVerticalScrollBar().setUnitIncrement(16);
		add(scroll, BorderLayout.CENTER);
		JPanel toastHolder = new JPanel(new BorderLayout());
		toastHolder.setBackground(Theme.BG);
		toastHolder.setBorder(new EmptyBorder(0, DataLayout.PAD, DataLayout.PAD, DataLayout.PAD));
		toastHolder.add(toastView, BorderLayout.CENTER);
		add(toastHolder, BorderLayout.SOUTH);
		rebuild();
	}

	/** Re-reads the accounts and redraws (call on the EDT, e.g. when the screen is shown or accounts change). */
	public void rebuild()
	{
		markV1FilesStale();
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
			FlatButton back = DataLayout.button("< Back", FlatButton.Style.LINK).onClick(onBack);
			JPanel head = new JPanel(new BorderLayout());
			head.setOpaque(false);
			head.add(back, BorderLayout.WEST);
			JLabel title = DataLayout.label("Data", Theme.bold(), Theme.TEXT);
			title.setHorizontalAlignment(JLabel.CENTER);
			head.add(title, BorderLayout.CENTER);
			head.setBorder(new EmptyBorder(2, 0, 4, 0));
			content.add(DataLayout.fill(head));
		}
		if (selected == null)
		{
			content.add(DataLayout.text("No account has trades on this computer yet. Your accounts show up here after"
				+ " your first trade.", Theme.LIGHT, INNER + 2 * DataLayout.PAD));
			content.add(about());
			refresh();
			return;
		}
		accountBox.setPreferredSize(new Dimension(DataLayout.WIDTH - 2 * DataLayout.PAD, 24));
		content.add(DataLayout.fill(accountBox));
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
		return block(title, null, Theme.LIGHT, false, card);
	}

	/**
	 * A folding section: "Title · status ›". Starts open when {@code attention} (something to decide or a problem), and
	 * remembers what the user toggled while the screen lives.
	 */
	private JPanel block(String title, String status, Color statusColor, boolean attention, JPanel card)
	{
		boolean isOpen = open.getOrDefault(title, attention);
		JPanel p = DataLayout.stack(null);
		p.add(DataLayout.foldHeader(title, status, statusColor, isOpen, () ->
		{
			open.put(title, !isOpen);
			rebuildContent();
		}));
		if (isOpen)
		{
			p.add(DataLayout.fill(card));
		}
		if (attention)
		{
			// the one thing to decide stands out: an amber edge down the section (amber = needs a look), so it never
			// reads as one more card among export and help blocks
			p.setBorder(javax.swing.BorderFactory.createMatteBorder(0, 3, 0, 0, Theme.WARN));
		}
		return DataLayout.left(p);
	}

	private JPanel upgrade()
	{
		Migration m = model.migration(selected);
		JPanel card = DataLayout.card();
		switch (m.state)
		{
			case WAITING_FOR_CONFIRMATION:
				// the header already says "review and confirm": the card leads with the numbers, then the button
				card.add(DataLayout.label(m.choice != null ? m.choice : "Upgraded", Theme.regular(), Theme.TEXT));
				break;
			case CONFIRMED:
				card.add(DataLayout.label(m.choice != null ? m.choice : "Upgraded", Theme.regular(), Theme.TEXT));
				break;
			case IN_PROGRESS:
				card.add(DataLayout.label("Building the ledger…", Theme.regular(), Theme.TEXT));
				card.add(DataLayout.text("Trades you make meanwhile are kept and added once it is done.", Theme.LIGHT, INNER));
				break;
			case NEEDS_SETUP:
				card.add(DataLayout.label("Ready to review", Theme.regular(), Theme.TEXT));
				card.add(DataLayout.text("Pick how 2.0 counts this history in the setup window. Applying another choice"
					+ " rebuilds it from the 1.x file; trades made in 2.0 since are kept.", Theme.LIGHT, INNER));
				break;
			case FAILED:
				card.add(DataLayout.label("Couldn't finish", Theme.regular(), Theme.LOSS));
				card.add(DataLayout.text("2.0 records this account from an empty history meanwhile, and the 1.x file is kept."
					+ " Retry from the sidebar card.", Theme.LIGHT, INNER));
				break;
			default:
				card.add(DataLayout.label("Not upgraded yet", Theme.regular(), Theme.TEXT));
				card.add(DataLayout.text("This build still keeps your history in the 1.x file. The upgrade comes with the"
					+ " 2.0 storage.", Theme.LIGHT, INNER));
		}
		if (m.detail != null)
		{
			card.add(DataLayout.text(m.detail, Theme.TEXT, INNER));
		}
		if (m.state == Migration.State.WAITING_FOR_CONFIRMATION)
		{
			card.add(DataLayout.gap(6));
			card.add(DataLayout.fill(DataLayout.button("Looks right", FlatButton.Style.PRIMARY)
				.disabled(model.confirmUpgradeUnavailableReason(selected))
				.onClick(() -> run(() -> model.confirmUpgrade(selected), "Upgrade confirmed", true))));
			card.add(DataLayout.gap(2));
			card.add(DataLayout.text("2.0 picked the recommended way to count this history. \"Review…\" shows the other"
				+ " choices.", Theme.DIM, INNER));
		}
		card.add(DataLayout.gap(4));
		card.add(DataLayout.button("Review…", FlatButton.Style.OUTLINE)
			.disabled(m.canReview ? null : "Available for an account upgraded from a 1.x file")
			.onClick(() -> run(() -> model.reviewUpgrade(selected), null)));
		String status;
		Color color;
		switch (m.state)
		{
			case WAITING_FOR_CONFIRMATION:
				status = "upgraded";
				color = Theme.WARN;
				break;
			case CONFIRMED:
				status = "done";
				color = Theme.LIGHT;
				break;
			case IN_PROGRESS:
				status = "building…";
				color = Theme.INFO;
				break;
			case NEEDS_SETUP:
				status = "ready to review";
				color = Theme.WARN;
				break;
			case FAILED:
				status = "couldn't finish";
				color = Theme.LOSS;
				break;
			default:
				status = "not yet";
				color = Theme.LIGHT;
		}
		boolean attention = m.state == Migration.State.WAITING_FOR_CONFIRMATION || m.state == Migration.State.NEEDS_SETUP
			|| m.state == Migration.State.FAILED;
		return block("Upgrade to 2.0", status, color, attention, card);
	}

	private void markV1FilesStale()
	{
		v1Stale.addAll(v1Files.keySet());
		v1Stale.addAll(v1Errors.keySet());
	}

	/** Reads the account's 1.x file status on {@code background}; lands on the EDT and redraws. */
	private void readV1File(Account account)
	{
		String key = account.key;
		if (!v1Reading.add(key))
		{
			return;
		}
		v1Stale.remove(key);
		try
		{
			background.execute(() -> {
				V1File read = null;
				String error = null;
				try
				{
					read = model.v1File(account);
				}
				catch (RuntimeException | LinkageError e)
				{
					log.warn("data screen: reading the 1.x file status failed", e);
					error = e.getMessage() != null ? e.getMessage() : e.toString();
				}
				V1File f = read;
				String err = error;
				Runnable land = () -> {
					v1Reading.remove(key);
					if (f != null)
					{
						v1Files.put(key, f);
						v1Errors.remove(key);
					}
					else
					{
						v1Errors.put(key, err);
					}
				};
				if (SwingUtilities.isEventDispatchThread())
				{
					land.run(); // a same-thread executor (renders): the section being built reads it right away
				}
				else
				{
					SwingUtilities.invokeLater(() -> {
						land.run();
						rebuildContent();
					});
				}
			});
		}
		catch (java.util.concurrent.RejectedExecutionException e)
		{
			v1Reading.remove(key); // shutting down
		}
	}

	private JPanel v1File()
	{
		if ((!v1Files.containsKey(selected.key) && !v1Errors.containsKey(selected.key)) || v1Stale.contains(selected.key))
		{
			readV1File(selected);
		}
		V1File f = v1Files.get(selected.key);
		JPanel card = DataLayout.card();
		if (f == null)
		{
			String error = v1Errors.get(selected.key);
			if (error == null)
			{
				card.add(DataLayout.text("Checking the 1.x file…", Theme.INFO, INNER));
				return block("1.x file", "checking…", Theme.INFO, false, card);
			}
			card.add(DataLayout.text("Couldn't check the 1.x file: " + error, Theme.LIGHT, INNER));
			return block("1.x file", "unknown", Theme.LIGHT, false, card);
		}
		card.add(DataLayout.kv("File", f.fileName, Theme.TEXT));
		switch (f.state)
		{
			// the status is in the section header; the card says what it means
			case FROZEN:
			case NONE:
				card.add(DataLayout.text(f.state == V1File.State.NONE ? "This account has no 1.x file: 2.0 started it."
					: "Kept as it was " + (f.stoppedAt != null ? "on " + day(f.stoppedAt) + ", " : "") + "when 2.0 took over."
					+ " A 1.x client would show the history up to then; what it saves later is added to 2.0.",
					Theme.LIGHT, INNER));
				card.add(DataLayout.gap(4));
				card.add(DataLayout.button("Write my 2.0 trades into it", FlatButton.Style.OUTLINE)
					.disabled(model.writeV1CopyUnavailableReason(selected))
					.onClick(() -> run(() -> model.writeV1Copy(selected), "Your 2.0 trades are in the 1.x file")));
				card.add(DataLayout.gap(2));
				card.add(DataLayout.text("Only before going back to 1.x. Close every RuneLite client running an older version"
					+ " of the plugin first: one still open keeps its own copy and overwrites the file.", Theme.DIM, INNER));
				break;
			case COMPRESSED:
				card.add(DataLayout.text(f.savedOver ? "An older version of the plugin that was open when it was restored saved its own"
					+ " shorter copy over it. 2.0 has all the trades, and keeps the full file compressed. Close that client, then restore"
					+ " it again." : f.startedSince ? "2.0 keeps it compressed. An older version of the plugin started a new file under"
					+ " this name since: what it saves is added to 2.0. Restoring brings the full one back, and keeps the other."
					: "2.0 keeps it compressed: nothing uses it any more. An older version of the plugin"
					+ " doesn't find it, and would start with an empty history.", Theme.LIGHT, INNER));
				card.add(DataLayout.gap(4));
				card.add(DataLayout.button("Restore the 1.x file", FlatButton.Style.OUTLINE)
					.onClick(() -> run(() -> model.restoreV1File(selected), "The 1.x file is back")));
				card.add(DataLayout.gap(4));
				card.add(DataLayout.button("Write my 2.0 trades into it", FlatButton.Style.OUTLINE)
					.disabled(model.writeV1CopyUnavailableReason(selected))
					.onClick(() -> run(() -> model.writeV1Copy(selected), "The 1.x file is back, with your 2.0 trades")));
				card.add(DataLayout.gap(2));
				card.add(DataLayout.text("Before going back to 1.x. Close every RuneLite client running an older version of the"
					+ " plugin first: one still open keeps its own copy and overwrites the file.", Theme.DIM, INNER));
				break;
			default:
				card.add(DataLayout.text("The only copy of this account's history in this build.", Theme.LIGHT, INNER));
		}
		if (f.lastWritten != null && f.lastWritten.getEpochSecond() > 0)
		{
			card.add(DataLayout.kv("Last written by 2.0", day(f.lastWritten), Theme.LIGHT));
		}
		String status = f.state == V1File.State.FROZEN ? "frozen" : f.state == V1File.State.COMPRESSED ? "compressed"
			: f.state == V1File.State.NONE ? "none" : "in use";
		return block("1.x file", status, Theme.LIGHT, false, card);
	}

	private JPanel groups()
	{
		List<Group> groups = model.groups();
		JPanel card = DataLayout.card();
		card.add(DataLayout.text("Grouped accounts share holdings: an alt's buy can count for the main's sale. One group per"
			+ " account.", Theme.LIGHT, INNER));
		card.add(DataLayout.gap(4));

		JComboBox<Object> box = new JComboBox<>();
		box.setFont(Theme.small());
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
		card.add(DataLayout.fill(box));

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
				card.add(DataLayout.gap(3));
				card.add(DataLayout.text(count + " accounts in " + g.name, Theme.DIM, INNER));
				for (String name : names(g))
				{
					card.add(DataLayout.text("· " + name, Theme.TEXT, INNER));
				}
				if (joining)
				{
					card.add(DataLayout.text("· " + selected.name + " (joining)", Theme.WARN, INNER));
				}
			}
		}
		if (pendingPreview != null)
		{
			card.add(DataLayout.gap(4));
			JPanel preview = DataLayout.card(Theme.BANNER_BG, Theme.BANNER_EDGE);
			preview.add(DataLayout.label("Not applied yet", Theme.small(), Theme.WARN));
			preview.add(DataLayout.text(pendingPreview.summary, Theme.TEXT, INNER - 12));
			if (pendingPreview.available)
			{
				JPanel buttons = DataLayout.row(null, 4);
				buttons.add(DataLayout.button("Apply", FlatButton.Style.PRIMARY).onClick(() -> {
					String target = pendingGroup;
					pendingPreview = null;
					run(() -> model.applyGroupChange(selected, target), "Group changed. Undo it from Changes.");
				}));
				buttons.add(DataLayout.button("Cancel", FlatButton.Style.OUTLINE).onClick(() -> {
					pendingPreview = null;
					rebuildContent();
				}));
				preview.add(DataLayout.gap(3));
				preview.add(DataLayout.left(buttons));
			}
			card.add(DataLayout.fill(preview));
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
		return block("Account group", groupStatus, pendingPreview != null ? Theme.WARN : Theme.LIGHT, pendingPreview != null, card);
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
		JPanel card = DataLayout.card();
		if (rules.isEmpty())
		{
			card.add(DataLayout.text("No standing rules. When you answer something in To review and tick \"Always do this\","
				+ " the rule shows up here.", Theme.LIGHT, INNER));
		}
		for (Rule r : rules)
		{
			// the rule gets the full width; its date and "Turn off" go on the line under it
			JPanel line = DataLayout.stack(null);
			line.add(DataLayout.text(r.text, Theme.TEXT, INNER));
			JPanel meta = new JPanel(new BorderLayout(4, 0));
			meta.setOpaque(false);
			meta.add(DataLayout.label(r.since != null ? "since " + day(r.since) : "", Theme.small(), Theme.DIM), BorderLayout.WEST);
			meta.add(DataLayout.button("Turn off", FlatButton.Style.LINK)
				.onClick(() -> run(() -> model.turnOffRule(selected, r), "Rule turned off for new trades.")), BorderLayout.EAST);
			line.add(DataLayout.fill(meta));
			line.setBorder(new EmptyBorder(1, 0, 4, 0));
			card.add(DataLayout.fill(line));
		}
		if (!rules.isEmpty())
		{
			card.add(DataLayout.text("Turning one off keeps what it already changed (undo that from the item's Changes).",
				Theme.DIM, INNER));
		}
		return block("Standing rules", rules.isEmpty() ? "none" : rules.size() == 1 ? "1 rule" : rules.size() + " rules", Theme.LIGHT, false, card);
	}

	private JPanel exports()
	{
		JPanel card = DataLayout.card();
		HistoryCsv csv = model.csv();

		card.add(DataLayout.subhead("Spreadsheet (CSV)"));
		JPanel pick = new JPanel(new BorderLayout(4, 0));
		pick.setOpaque(false);
		JComboBox<HistoryCsv.Kind> kind = new JComboBox<>(HistoryCsv.Kind.values());
		kind.setFont(Theme.small());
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
					l.setForeground(Theme.DIM);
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
		period.setFont(Theme.small());
		period.setFocusable(false);
		period.setSelectedItem(csvPeriod);
		period.addActionListener(e -> csvPeriod = (DataPeriod) period.getSelectedItem());
		period.setPreferredSize(new Dimension(INNER - 98 - 4, 22));
		pick.add(kind, BorderLayout.WEST);
		pick.add(period, BorderLayout.CENTER);
		card.add(DataLayout.fill(pick));
		card.add(DataLayout.gap(3));
		String why = csv.unavailableReason(csvKind);
		card.add(DataLayout.button("Export CSV…", FlatButton.Style.OUTLINE).disabled(why).onClick(this::exportCsv));
		if (why != null)
		{
			card.add(DataLayout.text(why, Theme.DIM, INNER));
		}

		card.add(DataLayout.gap(8));
		card.add(DataLayout.subhead("Backup"));
		card.add(DataLayout.text("This account in one file: a copy, or a move to another computer. Restore skips what's"
			+ " already there.", Theme.LIGHT, INNER));
		card.add(DataLayout.gap(3));
		String backupWhy = model.backupUnavailableReason(selected);
		JPanel backup = DataLayout.row(null, 4);
		backup.add(DataLayout.button("Back up…", FlatButton.Style.OUTLINE).disabled(backupWhy).onClick(this::backup));
		backup.add(DataLayout.button("Restore…", FlatButton.Style.OUTLINE).disabled(backupWhy).onClick(this::restore));
		card.add(DataLayout.left(backup));
		if (backupWhy != null)
		{
			card.add(DataLayout.text(backupWhy, Theme.DIM, INNER));
		}

		card.add(DataLayout.gap(8));
		card.add(DataLayout.subhead("Trades the plugin missed"));
		card.add(DataLayout.text("Open the GE History tab in game: missing trades come ticked, ready to add. Nothing is"
			+ " added twice.", Theme.LIGHT, INNER));
		return block("Export & backup", "CSV, backup", Theme.LIGHT, false, card);
	}

	private JPanel delete()
	{
		JPanel card = DataLayout.card();
		card.add(DataLayout.text("Removes this account's history from this computer (not from osrs.cloud).", Theme.LIGHT, INNER));
		card.add(DataLayout.gap(3));
		String why = model.deleteBlockedReason(selected);
		card.add(DataLayout.button("Delete " + selected.name + "…", FlatButton.Style.WARN).disabled(why).onClick(this::confirmDelete));
		if (why != null)
		{
			card.add(DataLayout.text(why, Theme.DIM, INNER));
		}
		return block("Delete account", why == null ? null : "not available", Theme.LIGHT, false, card);
	}

	private JPanel about()
	{
		JPanel card = DataLayout.card();
		card.add(DataLayout.kv("Flipping Utilities", model.buildLabel(), Theme.TEXT));
		card.add(DataLayout.gap(4));
		JPanel links = DataLayout.row(null, 10);
		links.add(DataLayout.button("Discord", FlatButton.Style.LINK).onClick(() -> LinkBrowser.browse(DISCORD)));
		links.add(DataLayout.button("GitHub", FlatButton.Style.LINK).onClick(() -> LinkBrowser.browse(GITHUB)));
		links.add(DataLayout.button("Twitter", FlatButton.Style.LINK).onClick(() -> LinkBrowser.browse(TWITTER)));
		links.add(DataLayout.button("Website", FlatButton.Style.LINK).onClick(() -> LinkBrowser.browse(WEBSITE)));
		card.add(DataLayout.left(links));
		card.add(DataLayout.gap(3));
		card.add(DataLayout.text("Settings are in RuneLite's configuration panel, under Flipping Utilities.", Theme.DIM, INNER));
		if (selected != null)
		{
			card.add(DataLayout.gap(8));
			card.add(DataLayout.subhead("Help test 2.0"));
			card.add(DataLayout.text("Every account in one anonymised file (no names) to send to the developers.", Theme.LIGHT, INNER));
			card.add(DataLayout.gap(3));
			card.add(DataLayout.button("Export my history…", FlatButton.Style.OUTLINE).onClick(this::exportAnonymised));
		}
		return block("About", model.buildLabel(), Theme.LIGHT, false, card);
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
				return model.csv().write(kind, model.csvAccount(account), period.range(Instant.now(), ZoneId.systemDefault()), out);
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
		String v1File = model.deletableV1File(account);
		javax.swing.JCheckBox alsoV1 = v1File == null ? null
			: new javax.swing.JCheckBox("Also delete its 1.x file (" + v1File + ")", false);
		Object message = "Delete " + account.name + "'s history from this computer?\nThis can't be undone. Export it first to keep a copy."
			+ (model.compressedV1GoesAlong(account) ? "\nThe compressed copy of its 1.x file goes along." : "");
		if (alsoV1 != null)
		{
			alsoV1.setToolTipText("Unticked, the 1.x file stays for a 1.x client, and 2.0 doesn't set the account up from it again");
			alsoV1.getAccessibleContext().setAccessibleDescription(alsoV1.getToolTipText());
			message = new Object[]{message, alsoV1};
		}
		int choice = JOptionPane.showOptionDialog(this, message,
			"Delete account", JOptionPane.YES_NO_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE, null, options, options[0]);
		boolean withV1 = alsoV1 != null && alsoV1.isSelected();
		if (choice == 1)
		{
			run(() -> model.delete(account, withV1), "Deleted " + account.name + ".", true);
		}
		else if (choice == 0)
		{
			exportThenDelete(account, withV1);
		}
	}

	private void exportThenDelete(Account account, boolean withV1)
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
			model.delete(account, withV1);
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
		try
		{
			background.execute(() -> {
				try
				{
					T value = work.get();
					SwingUtilities.invokeLater(() -> {
						busy = false;
						// an action may have changed the 1.x file (confirm, keep updated, restore): read it again
						markV1FilesStale();
						onDone.accept(value);
					});
				}
				catch (Exception | LinkageError e)
				{
					log.warn("data screen action failed", e);
					String message = e.getMessage() != null ? e.getMessage() : e.toString();
					SwingUtilities.invokeLater(() -> {
						busy = false;
						markV1FilesStale();
						showToast(message, true);
					});
				}
			});
		}
		catch (java.util.concurrent.RejectedExecutionException e)
		{
			busy = false; // the plugin is shutting down
		}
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
