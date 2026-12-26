package com.flippingutilities.v2.ui;

import com.flippingutilities.utilities.ClockTime;
import com.flippingutilities.v2.data.DataPeriod;
import com.flippingutilities.v2.storage.export.CsvExporter;
import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.MenuButton;
import com.flippingutilities.v2.ui.components.Notice;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.SettingRow;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.CloudSnapshot;
import com.flippingutilities.v2.ui.model.DataSnapshot;
import com.flippingutilities.v2.ui.model.DataSource;
import com.flippingutilities.v2.ui.model.OldNameBack;
import com.flippingutilities.v2.ui.model.RestoreCheck;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Rectangle;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import lombok.Value;
import net.runelite.client.util.Filepath;

/**
 * Backup and data, of the account picked at the top (or of all of them): a row for each thing a player comes to do, which
 * says what it is about and does it, or unfolds what it needs first. One is open at a time. Nothing is replaced or removed
 * without a question that says what goes and what stays, and after it there is an undo. Everything runs on the sidebar's
 * worker; the row that was pressed says so ({@link SidebarController#busy}).
 */
public class DataScreen extends Screen
{
	/** Asks for a file on the EDT; null: cancelled. */
	interface Files
	{
		Filepath save(String name, String kind, String extension);

		Filepath open(String kind, String... extensions);
	}

	@Value
	private static class Kind
	{
		CsvExporter.Kind kind;
		String label;
		String slug;
		String what;
	}

	/** A row and what unfolds under it. */
	private static final class Part extends Stack
	{
		final SettingRow row;
		final Stack card = new Stack(6, Theme.CARD);

		Part(SettingRow row)
		{
			super(0);
			this.row = row;
			card.setBorder(new EmptyBorder(2, 7, 8, 7));
			with(row, card);
			fold(true);
		}

		boolean isOpen()
		{
			return card.isVisible();
		}

		/** Empties the card. The keyboard goes to the row: Tab leads to what comes in the card. */
		void clear()
		{
			keepFocus();
			card.removeAll();
		}

		private void keepFocus()
		{
			if (Ui.hasFocus(card))
			{
				row.requestFocusInWindow();
			}
		}

		void fold(boolean folded)
		{
			if (folded)
			{
				keepFocus();
			}
			card.setVisible(!folded);
			row.open(!folded);
		}
	}

	private static final Kind[] KINDS = {
		new Kind(CsvExporter.Kind.TRANSACTIONS, "Flips", "flips", "A line for each flip, with its profit"),
		new Kind(CsvExporter.Kind.TRADES, "Offers", "offers", "A line for each buy or sell offer"),
		new Kind(CsvExporter.Kind.FILLS, "Partial fills", "fills", "A line each time a part of an offer filled")};

	private static final String ONE_ACCOUNT = "Pick one account at the top";
	private static final String CSV = "Your flips or offers, of any period";
	private static final String GO_BACK = "Take your 2.0 trades along";
	private static final String COMPARE = "And what you still have of old stock";
	private static final String HELP = "Save your history without names";
	private static final String WAIT = "Wait until it's done";
	/** {@link SidebarController#busy} while an old name's history is added. */
	static final String ADDING = "Adding the history…";

	private Files files = new Dialogs();
	private final BackHeader header;
	private final WrapText nothing = WrapText.small("", Theme.LIGHT);
	private final FlatButton setUp = FlatButton.primary("Set it up…", nav::openMigration);

	private final SettingRow backup = new SettingRow("Back up…", "", this::backup);
	private final Part restore = new Part(new SettingRow("Restore", "", this::pickRestore));
	private final Part csv = new Part(new SettingRow("Save a spreadsheet", CSV, () -> toggle(this.csv)));
	private final MenuButton csvKind = new MenuButton(KINDS[0].getLabel()).onCard();
	private final MenuButton csvPeriod = new MenuButton(DataPeriod.ALL_TIME.toString()).onCard();
	private final WrapText csvWhat = WrapText.small(KINDS[0].getWhat(), Theme.LIGHT);
	private final FlatButton csvSave = FlatButton.primary("Save spreadsheet…", this::saveCsv);
	private Kind kind = KINDS[0];
	private DataPeriod period = DataPeriod.ALL_TIME;
	private final Part delete = new Part(new SettingRow("Delete history", "", this::askDelete));
	private final Stack deleted = new Stack(2);

	private final Part oldName = new Part(new SettingRow("1.x history of an old name", "", () -> toggle(this.oldName)));
	private DataSnapshot.Account oldNameShown;
	private String oldNameWait;
	/** The file it asks about, null: it shows the list. */
	private String oldNamePicked;
	/** What taking the old name's history out would do, while the question about it is open. */
	private OldNameBack oldNameBack;
	/** The account another page asked it for: it unfolds once that one is read. */
	private String oldNameAsked;
	private final Stack rare = new Stack(2);
	private final Part v1 = new Part(new SettingRow("Go back to 1.x", GO_BACK, () -> toggle(this.v1)));
	private final SettingRow review = new SettingRow("Compare with 1.x…", COMPARE, nav::openMigration);
	private final Part dev = new Part(new SettingRow("Help the developers", HELP, () -> toggle(this.dev)));
	private final FlatButton devSave = FlatButton.primary("Save anonymous copy…", this::anonymousCopy);
	private final Part[] parts = {restore, csv, delete, oldName, v1, dev};

	private DataSnapshot shown;
	private AccountScope scope;
	/** The row whose action runs. */
	private SettingRow doing;
	private List<DataSnapshot.Deleted> deletedShown = new ArrayList<>();
	private String deletedWait;
	private DataSnapshot.Account v1Shown;
	private String v1Wait;

	public DataScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("Backup and data", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD + 2));
		add(header, BorderLayout.NORTH);
		body.add(nothing);
		body.add(setUp);

		for (Kind k : KINDS)
		{
			csvKind.option(k.getLabel(), () ->
			{
				kind = k;
				csvKind.setText(k.getLabel());
				csvWhat.rich(k.getWhat());
			});
		}
		for (DataPeriod p : DataPeriod.values())
		{
			csvPeriod.option(p.toString(), () ->
			{
				period = p;
				csvPeriod.setText(p.toString());
			});
		}
		csv.card.with(Ui.buttons(csvKind, csvPeriod), csvWhat, csvSave);
		body.add(new Stack(2).with(backup, restore, csv, delete));
		body.add(deleted);

		dev.card.with(WrapText.small("All your accounts in one file, without names. It helps to find what 2.0 counts wrong.", Theme.LIGHT), devSave);
		body.add(Ui.spacer(2));
		body.add(rare.with(oldName, v1, review, dev));
		bind(null);
	}

	private DataSource source()
	{
		return ctl.sources().getData();
	}

	/** Shown from another page: questions left open are gone. */
	void opened()
	{
		oldNameAsked = null;
		closeCards();
		refresh();
		scrollTop();
	}

	/** Unfolds the history of the account's old name. */
	void openOldName(String accountId)
	{
		oldNameAsked = accountId;
		bind(shown);
	}

	private void closeCards()
	{
		if (oldNamePicked != null)
		{
			pickOldName(oldNameShown, oldNameWait); // the list, the next time it opens
		}
		if (oldNameBack != null)
		{
			tellOldName(oldNameShown, oldNameWait);
		}
		for (Part p : parts)
		{
			p.fold(true);
		}
	}

	private void toggle(Part p)
	{
		if (p.isOpen())
		{
			closeAll();
		}
		else
		{
			open(p);
		}
	}

	private void open(Part p)
	{
		closeCards();
		p.fold(false);
		scrollTo(p);
	}

	private void scrollTo(Part p)
	{
		revalidate();
		repaint();
		SwingUtilities.invokeLater(() -> p.scrollRectToVisible(new Rectangle(0, 0, p.getWidth(), p.getHeight())));
	}

	private void closeAll()
	{
		closeCards();
		revalidate();
	}

	/** @param from the row that says it is running */
	private void act(SettingRow from, String words, Supplier<ActionResult> action)
	{
		doing = from;
		ctl.act(words, action);
	}

	@Override
	public void refresh()
	{
		AccountScope now = ctl.scope();
		if (!now.equals(scope))
		{
			scope = now;
			closeCards();
		}
		load("data", () -> source().data(ctl.scope()), this::bind);
	}

	@Override
	void busyChanged()
	{
		bind(shown);
	}

	private void bind(DataSnapshot s)
	{
		shown = s;
		boolean loaded = s != null && s.isRunning();
		boolean any = loaded && !s.getRecorded().isEmpty();
		DataSnapshot.Account a = loaded ? s.getAccount() : null;
		boolean ready = a != null && a.isRecorded();
		boolean notSetUp = a != null && !ready;
		nothing.setVisible(!loaded || notSetUp || (!any && s.getDeleted().isEmpty()));
		nothing.rich(!loaded ? "Loading your history…" : notSetUp ? a.getRef().getDisplayName() + " isn't set up in 2.0 yet."
			: "Log in to the game to back up your history here, or to restore a backup.");
		setUp.setVisible(notSetUp);

		String running = ctl.busy();
		boolean wait = running != null;
		String who = !any ? "" : s.getRecorded().size() == 1 ? "All of " + s.getRecorded().get(0).getDisplayName()
			: "Your " + s.getRecorded().size() + " accounts";
		row(backup, backup, any, who + " in one file", wait);
		row(restore, restore.row, any, !ready ? ONE_ACCOUNT : a.getBackups().isEmpty() ? "From a backup file"
			: "Last automatic backup " + ClockTime.day(a.getBackups().get(0).getAt(), ctl.sources().zone()), wait || !ready);
		row(csv, csv.row, any, CSV, wait);
		csvSave.disabled(wait ? WAIT : null);
		String blocked = a == null ? ONE_ACCOUNT : a.getDeleteBlocked();
		row(delete, delete.row, any || a != null, blocked != null ? blocked : "All of " + a.getRef().getDisplayName() + " on this computer",
			wait || blocked != null);
		bindDeleted(loaded ? s.getDeleted() : new ArrayList<>(), wait ? WAIT : null);

		// (a file that is being added waits for nobody: the row says so until it is there)
		row(oldName, oldName.row, ready && (a.getOldName() != null || !a.getOldNames().isEmpty()) || wait && doing == oldName.row,
			ready && a.getOldName() != null ? "From " + a.getOldName() : "Did you change your name?", wait);
		bindOldName(a, wait ? WAIT : null);
		// (the page can be older than the file: it unfolds with the row then)
		if (a != null && a.getRef().getId().equals(oldNameAsked) && !wait && oldName.isVisible())
		{
			oldNameAsked = null;
			if (!oldName.isOpen())
			{
				open(oldName);
			}
		}
		row(v1, v1.row, ready && a.getV1() != DataSnapshot.V1.NONE, GO_BACK, wait);
		bindV1(a, wait ? WAIT : null);
		row(review, review, ready && a.isCanReview(), COMPARE, wait);
		row(dev, dev.row, any || a != null || !deletedShown.isEmpty(), HELP, wait);
		devSave.disabled(wait ? WAIT : null);

		if (!wait)
		{
			doing = null;
		}
		if (doing != null)
		{
			doing.state(Glyph.CLOCK, running, Theme.INFO);
		}
		// an undo, or an account that comes back, has no row
		header.setRight(doing == null ? running : null);
		revalidate();
		repaint();
	}

	/** @param whole the row with what unfolds under it */
	private static void row(JComponent whole, SettingRow row, boolean visible, String state, boolean off)
	{
		whole.setVisible(visible);
		row.state(null, state, Theme.LIGHT).off(off);
	}

	// ------------------------------------------------------------------ backup and restore

	private void backup()
	{
		List<AccountRef> of = shown.getRecorded();
		String name = of.size() == 1 ? of.get(0).getDisplayName() : "all-accounts";
		Filepath file = files.save(name + "-backup-" + today() + ".jsonl", "Backup", "jsonl");
		if (file != null)
		{
			AccountScope asked = ctl.scope();
			act(backup, "Backing up…", () -> source().backup(asked, file));
		}
	}

	private String today()
	{
		return LocalDate.now(ctl.sources().getClock()).toString();
	}

	/** Where from: the automatic backups, or a file. */
	private void pickRestore()
	{
		if (restore.isOpen())
		{
			closeAll();
			return;
		}
		List<DataSnapshot.Backup> backups = shown.getAccount().getBackups();
		if (backups.isEmpty())
		{
			openRestore();
			return;
		}
		restore.clear();
		restore.card.add(WrapText.small("Automatic backups, each made before", Theme.TEXT));
		Stack list = new Stack(0);
		restore.card.add(list);
		for (DataSnapshot.Backup b : backups)
		{
			FlatButton link = FlatButton.link(when(b.getAt()), () -> checkRestore(b.getFile())).alignLeft();
			link.setFont(Theme.small());
			JPanel line = Ui.row(link, null, Txt.small(reason(b.getReason()), Theme.LIGHT), 6);
			line.setPreferredSize(new Dimension(0, 24));
			list.add(line);
		}
		restore.card.add(FlatButton.outline("From a backup file…", this::openRestore));
		open(restore);
	}

	private String when(long at)
	{
		return ClockTime.dayAndTime(at, ctl.sources().zone());
	}

	/** After "made before". */
	private static String reason(String reason)
	{
		switch (reason)
		{
			case "before-restore":
				return "a restore";
			case "before-delete":
				return "the delete";
			case "before-upgrade":
				return "the upgrade";
			case "before-rebuild":
				return "a new upgrade";
			case "before-claim":
				return "an old 1.x history was added";
			case "before-unclaim":
				return "an old 1.x history was taken out";
			case "before-deletions":
				return "deleting trades";
			default:
				return reason.replaceFirst("^before-", "").replace('-', ' ');
		}
	}

	private void openRestore()
	{
		Filepath file = files.open("Backup", "jsonl", "gz");
		if (file != null)
		{
			checkRestore(file);
		}
	}

	private void checkRestore(Filepath file)
	{
		String id = shown.getAccount().getRef().getId();
		doing = restore.row;
		ctl.ask("Reading the backup…", () -> source().check(id, file), c ->
		{
			if (shown == null || shown.getAccount() == null || !shown.getAccount().getRef().getId().equals(id))
			{
				return; // another account shows now
			}
			askRestore(c == null ? RestoreCheck.refused("The backup couldn't be read") : c);
		});
	}

	private void askRestore(RestoreCheck c)
	{
		Stack card = restore.card;
		restore.clear();
		if (c.getRefused() != null)
		{
			card.add(new Notice().set(Glyph.ALERT, Theme.WARN, c.getRefused() + "."));
			card.add(Ui.buttons(FlatButton.outline("Another file…", this::openRestore), FlatButton.outline("Close", this::closeAll)));
			open(restore);
			return;
		}
		boolean automatic = shown.getAccount().getBackups().stream().anyMatch(b -> b.getFile().equals(c.getFile()));
		String backupOf = (automatic ? "the automatic backup" : "your backup file") + (c.getMadeAt() <= 0 ? "" : " of " + when(c.getMadeAt()));
		card.add(WrapText.small("Replace the history of " + c.getName() + " with " + backupOf + "?", Theme.TEXT));
		if (c.getSince() > 0)
		{
			card.add(new Notice().set(Glyph.ALERT, Theme.WARN, UiFormat.plural(c.getSince(), "newer offer", "newer offers")
				+ (c.getSince() == 1 ? " isn't" : " aren't") + " in it."));
		}
		CloudSnapshot cloud = ctl.sources().getCloud().cloud();
		if (c.getSince() > 0 && cloud.signedIn() && cloud.isSyncTrades())
		{
			card.add(WrapText.small("osrs.cloud adds them again. To go back without them, turn sync off first.", Theme.LIGHT));
		}
		card.add(WrapText.small("What you have now is kept as an automatic backup, so you can go back to it.", Theme.LIGHT));
		card.add(Ui.buttons(FlatButton.primary("Replace", () ->
		{
			closeAll();
			act(restore.row, "Restoring…", () -> source().restore(c.getAccountId(), c.getFile()));
		}), FlatButton.outline("Cancel", this::closeAll)));
		open(restore);
	}

	// ------------------------------------------------------------------ spreadsheet

	private void saveCsv()
	{
		List<AccountRef> of = shown.getRecorded();
		String name = (of.size() == 1 ? of.get(0).getDisplayName() : "all-accounts") + "-" + kind.getSlug()
			+ (period == DataPeriod.ALL_TIME ? "" : "-" + period.slug());
		Filepath file = files.save(name + ".csv", "Spreadsheet", "csv");
		if (file != null)
		{
			AccountScope s = ctl.scope();
			CsvExporter.Kind k = kind.getKind();
			DataPeriod p = period;
			act(csv.row, "Saving the spreadsheet…", () -> source().spreadsheet(s, k, p, file));
		}
	}

	// ------------------------------------------------------------------ delete and bring back

	private void askDelete()
	{
		if (delete.isOpen())
		{
			closeAll();
			return;
		}
		DataSnapshot.Account a = shown.getAccount();
		Stack card = delete.card;
		delete.clear();
		card.add(WrapText.small("Delete every trade of " + a.getRef().getDisplayName() + " from this computer?", Theme.TEXT));
		JCheckBox alsoV1 = Ui.check(new JCheckBox("Also " + a.getV1File() + ", its 1.x file"));
		alsoV1.setForeground(Theme.TEXT);
		if (a.isV1Deletable())
		{
			card.add(alsoV1);
		}
		CloudSnapshot cloud = ctl.sources().getCloud().cloud();
		String name = a.getRef().getDisplayName();
		Integer unsent = a.getUnsent();
		boolean off = !cloud.isSyncTrades() || cloud.getAccounts().stream().anyMatch(x -> a.getRef().getId().equals(x.getId()) && !x.isSynced());
		if (cloud.signedIn() && (unsent == null || unsent > 0))
		{
			card.add(new Notice().set(Glyph.ALERT, Theme.WARN, (unsent == null ? "osrs.cloud doesn't have the trades of " + name + "."
				: UiFormat.plural(unsent, "trade", "trades") + " of " + name + (unsent == 1 ? " isn't" : " aren't") + " on osrs.cloud.")
				+ " Only this page can bring " + (unsent != null && unsent == 1 ? "it" : "them") + " back."));
		}
		card.add(WrapText.small("You can bring all of it back later, on this page." + (!cloud.signedIn() || unsent == null ? "" : off
			? " Your copy on osrs.cloud stays." : " With sync on, osrs.cloud also brings " + (unsent > 0 ? "the rest" : "it")
				+ " back at the next login."), Theme.LIGHT));
		card.add(Ui.buttons(new FlatButton("Delete", FlatButton.Style.WARN).onClick(() ->
		{
			closeAll();
			boolean with = alsoV1.isSelected();
			act(delete.row, "Deleting…", () -> source().delete(a.getRef().getId(), with));
		}), FlatButton.outline("Cancel", this::closeAll)));
		open(delete);
	}

	private void bindDeleted(List<DataSnapshot.Deleted> list, String wait)
	{
		deleted.setVisible(!list.isEmpty());
		if (list.equals(deletedShown) && Objects.equals(wait, deletedWait))
		{
			return;
		}
		deletedShown = list;
		deletedWait = wait;
		deleted.removeAll();
		deleted.add(new SectionHeader("Deleted accounts"));
		for (DataSnapshot.Deleted d : list)
		{
			FlatButton back = FlatButton.outline("Bring back", () -> act(null, "Bringing back…", () -> source().bringBack(d.getKey())))
				.disabled(wait);
			JPanel line = Ui.row(new Stack(0).with(Txt.regular(d.getName(), Theme.TEXT), Txt.small(when(d.getAt()), Theme.LIGHT)), null, back, 6);
			line.setBorder(new EmptyBorder(4, 7, 4, 6));
			deleted.add(Theme.opaque(line, Theme.CARD));
		}
	}

	// ------------------------------------------------------------------ the history of an old name

	private void bindOldName(DataSnapshot.Account a, String wait)
	{
		if (!oldName.isVisible() || a == null || a.getOldNames().isEmpty() && a.getOldName() == null
			|| a.equals(oldNameShown) && Objects.equals(wait, oldNameWait))
		{
			return;
		}
		boolean same = oldNameShown != null && oldNameShown.getRef().getId().equals(a.getRef().getId());
		oldNameShown = a;
		oldNameWait = wait;
		// what the files hold comes in while the question is open: it stays
		DataSnapshot.OldName asked = !oldName.isOpen() ? null
			: a.getOldNames().stream().filter(o -> o.getFile().equals(oldNamePicked)).findFirst().orElse(null);
		if (a.getOldName() == null && asked != null)
		{
			askTakeOver(a, asked, wait);
		}
		else if (a.getOldName() == null)
		{
			pickOldName(a, wait);
		}
		else if (same && oldName.isOpen() && oldNameBack != null)
		{
			askGiveBack(a, oldNameBack, wait);
		}
		else
		{
			tellOldName(a, wait);
		}
	}

	private void pickOldName(DataSnapshot.Account a, String wait)
	{
		String name = a.getRef().getDisplayName();
		oldNamePicked = null;
		oldName.clear();
		oldName.card.add(WrapText.small("Which of these was " + name + " before?", Theme.TEXT));
		Stack list = new Stack(5);
		oldName.card.add(list);
		for (DataSnapshot.OldName o : a.getOldNames())
		{
			FlatButton link = FlatButton.link(o.getName(), () ->
			{
				askTakeOver(a, o, null);
				scrollTo(oldName);
			}).alignLeft();
			link.disabled(wait);
			// what it holds has a line of its own: a name can be as wide as the card
			list.add(new Stack(0).with(Ui.row(link, null, null, 0),
				Txt.small(o.isTakenOut() ? "Taken out before" : o.isTaken() ? "Now your other account's name" : holds(o), Theme.LIGHT)));
		}
		oldName.card.add(WrapText.small("Your other accounts don't need this: each loads when it logs in.", Theme.LIGHT));
	}

	private static String holds(DataSnapshot.OldName o)
	{
		return !o.isRead() ? o.isElsewhere() ? "In your other RuneLite client" : "Being read" : UiFormat.plural(o.getOffers(), "offer", "offers") + (o.getFirstYear() == 0 ? "" : " since " + o.getFirstYear());
	}

	/** Everything there is to tell whose it is. */
	private void askTakeOver(DataSnapshot.Account a, DataSnapshot.OldName o, String wait)
	{
		String name = a.getRef().getDisplayName();
		boolean elsewhere = o.isElsewhere() && !o.isRead();
		boolean damaged = o.getBackup() != null;
		oldNamePicked = o.getFile();
		oldName.clear();
		oldName.card.add(WrapText.small("Is " + o.getName() + " the old name of " + name + "?", Theme.TEXT));
		String years = o.getFirstYear() == 0 ? "" : o.getFirstYear() == o.getLastYear() ? ", " + o.getFirstYear() : ", " + o.getFirstYear() + " to " + o.getLastYear();
		oldName.card.add(new Stack(2).with(fact("1.x file", Txt.small(o.getFile(), Theme.TEXT)),
			fact("Offers", Txt.small(o.isRead() ? UiFormat.exact(o.getOffers()) + years : unread(o), Theme.TEXT)),
			fact("Profit in 1.x", o.isRead() ? Txt.small(UiFormat.signedGp(o.getProfit()), Theme.profit(o.getProfit())) : Txt.small(unread(o), Theme.TEXT)),
			fact("Will be added to", Txt.small(name, Theme.TEXT))));
		if (o.isTaken())
		{
			oldName.card.add(WrapText.small("Your account " + o.getName() + " gets this file when it logs in. Add it here only if " + name
				+ " had the name first.", Theme.WARN));
		}
		oldName.card.add(WrapText.small(damaged ? "This file is damaged; 1.x's backup of it is fine. To add it, close RuneLite, move the file away, rename "
			+ o.getBackup() + " to " + o.getFile() + " and start again." : elsewhere ? "Your other RuneLite client reads the 1.x files. Add it there."
			: "If it's the wrong one, you can take it out again here.", damaged || elsewhere ? Theme.WARN : Theme.LIGHT));
		oldName.card.add(Ui.buttons(FlatButton.primary("Yes, add it", () ->
		{
			closeAll();
			act(oldName.row, ADDING, () -> source().takeOver(a.getRef().getId(), o.getFile()));
		}).disabled(wait != null ? wait : damaged ? "Rename the backup first" : o.isRead() ? null : elsewhere ? "Add it in the other RuneLite client" : "2.0 is still reading the file"), FlatButton.outline("No", () ->
		{
			pickOldName(a, null);
			revalidate();
		})));
	}

	private static String unread(DataSnapshot.OldName o)
	{
		return o.isElsewhere() ? UiFormat.UNKNOWN : "being read";
	}

	private static JComponent fact(String label, Txt value)
	{
		return Ui.row(Txt.small(label, Theme.LIGHT), null, value, 6);
	}

	private void tellOldName(DataSnapshot.Account a, String wait)
	{
		oldNameBack = null;
		oldName.clear();
		oldName.card.add(WrapText.small("The 1.x history of " + a.getOldName() + " was added to " + a.getRef().getDisplayName()
			+ ". Not the same account?", Theme.TEXT));
		oldName.card.add(FlatButton.outline("Take it out…", () -> checkGiveBack(a.getRef().getId())).disabled(wait));
	}

	private void checkGiveBack(String id)
	{
		doing = oldName.row;
		ctl.ask("Counting its trades…", () -> source().checkGiveBack(id), b ->
		{
			DataSnapshot.Account a = shown == null ? null : shown.getAccount();
			if (a == null || !a.getRef().getId().equals(id) || a.getOldName() == null)
			{
				return; // another account shows now
			}
			open(oldName);
			askGiveBack(a, b == null ? OldNameBack.refused("Its trades couldn't be read") : b, ctl.busy() != null ? WAIT : null);
		});
	}

	private void askGiveBack(DataSnapshot.Account a, OldNameBack b, String wait)
	{
		String name = a.getRef().getDisplayName();
		oldNameBack = b;
		oldName.clear();
		if (b.getRefused() != null)
		{
			oldName.card.add(new Notice().set(Glyph.ALERT, Theme.WARN, b.getRefused() + (b.getRefused().endsWith(".") ? "" : ".")));
			oldName.card.add(Ui.buttons(FlatButton.outline("Close", this::closeAll)));
			return;
		}
		oldName.card.add(WrapText.small("Take the 1.x history of " + a.getOldName() + " out of " + name + "?", Theme.TEXT));
		Stack facts = new Stack(2).with(fact("Trades taken out", Txt.small(UiFormat.exact(b.getTrades()), Theme.TEXT)),
			fact("Trades that stay", Txt.small(UiFormat.exact(b.getStaying()), Theme.TEXT)));
		if (b.getChoices() > 0)
		{
			facts.with(fact("Your answers taken out with them", Txt.small(UiFormat.exact(b.getChoices()), Theme.WARN)));
		}
		oldName.card.add(facts);
		if (b.getAddedElsewhere() > 0)
		{
			oldName.card.add(WrapText.small((b.getTrades() == 0 ? "Another computer added these trades first, so they stay."
				: "Another computer added " + UiFormat.plural(b.getAddedElsewhere(), "trade", "trades") + " of it first, so "
				+ (b.getAddedElsewhere() == 1 ? "that one stays." : "those stay.")) + " Take the history out there too.", Theme.WARN));
		}
		oldName.card.add(WrapText.small("It then waits for " + a.getOldName() + " to log in. You can also add it here again.", Theme.LIGHT));
		oldName.card.add(Ui.buttons(new FlatButton("Take it out", FlatButton.Style.WARN).onClick(() ->
		{
			closeAll();
			act(oldName.row, "Taking it out…", () -> source().giveBack(a.getRef().getId()));
		}).disabled(wait), FlatButton.outline("Cancel", this::closeAll)));
	}

	// ------------------------------------------------------------------ the 1.x file

	private void bindV1(DataSnapshot.Account a, String wait)
	{
		if (!v1.isVisible() || (a.equals(v1Shown) && Objects.equals(wait, v1Wait)))
		{
			return;
		}
		v1Shown = a;
		v1Wait = wait;
		String id = a.getRef().getId();
		boolean kept = a.getV1() == DataSnapshot.V1.KEPT;
		v1.card.removeAll();
		v1.card.add(WrapText.small(kept ? a.getV1File() + " is as 1.x left it, without your 2.0 trades."
			: "2.0 put " + a.getV1File() + " away. 1.x would start empty.", Theme.LIGHT));
		v1.card.add(WrapText.small("First close every RuneLite that runs 1.x, or it writes over the file.", Theme.TEXT));
		v1.card.add(FlatButton.primary(kept ? "Add my 2.0 trades to it" : "Put it back with my 2.0 trades",
			() -> act(v1.row, "Writing the file…", () -> source().writeV1(id))).disabled(wait));
		if (!kept)
		{
			v1.card.add(FlatButton.outline("Put it back as it was", () -> act(v1.row, "Putting it back…", () -> source().unpackV1(id)))
				.disabled(wait));
		}
	}

	private void anonymousCopy()
	{
		Filepath file = files.save("flipping-history-anonymous.jsonl", "Anonymous copy", "jsonl");
		if (file != null)
		{
			act(dev.row, "Saving…", () -> source().anonymousCopy(file));
		}
	}

	// ------------------------------------------------------------------ files, and hooks for tests

	private final class Dialogs implements Files
	{
		@Override
		public Filepath save(String name, String kind, String extension)
		{
			return first(new Filepath.Chooser().setIsSave().setAcceptsFiles().setFileName(name).addExtensionFilter(kind, extension)
				.setDefaultExtension(extension).showDialog(DataScreen.this));
		}

		@Override
		public Filepath open(String kind, String... extensions)
		{
			return first(new Filepath.Chooser().setIsOpen().setAcceptsFiles().addExtensionFilter(kind, extensions).showDialog(DataScreen.this));
		}

		private Filepath first(List<Filepath> chosen)
		{
			return chosen == null || chosen.isEmpty() ? null : chosen.get(0);
		}
	}

	void files(Files files)
	{
		this.files = files;
	}

	SettingRow backupRow()
	{
		return backup;
	}

	SettingRow restoreRow()
	{
		return restore.row;
	}

	Stack restoreCard()
	{
		return restore.card;
	}

	SettingRow csvRow()
	{
		return csv.row;
	}

	FlatButton csvButton()
	{
		return csvSave;
	}

	SettingRow deleteRow()
	{
		return delete.row;
	}

	Stack deleteCard()
	{
		return delete.card;
	}

	Stack deletedList()
	{
		return deleted;
	}

	SettingRow oldNameRow()
	{
		return oldName.row;
	}

	Stack oldNameCard()
	{
		return oldName.card;
	}

	SettingRow v1Row()
	{
		return v1.row;
	}
}
