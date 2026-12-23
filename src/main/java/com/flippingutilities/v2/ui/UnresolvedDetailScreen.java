package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.AnswerRow;
import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.ChangeCard;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.RuleSummary;
import com.flippingutilities.v2.ui.model.UnresolvedChoice;
import com.flippingutilities.v2.ui.model.UnresolvedDetail;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/**
 * One question: what is known, the answers with what each does to profit, exactly what the picked one changes, and the
 * button that makes the change. Then the next one comes up.
 * <p>
 * A refresh keeps what the player picked, typed and ticked.
 */
public class UnresolvedDetailScreen extends Screen
{
	private static final int PRICE_W = 58;

	private final BackHeader header;
	private final JLabel icon = new JLabel();
	private final WrapText name = new WrapText(Theme.regular(), Theme.TEXT).lineGap(1);
	private final WrapText sale = WrapText.small("", Theme.DETAIL).lineGap(1);
	private final Txt question = Txt.regular("", Theme.TEXT);
	/** How much the answer picked beforehand is worth. */
	private final Txt sureness = Txt.small("", Theme.DETAIL);
	private final WrapText saw = WrapText.small("", Theme.DETAIL).lineGap(2);
	private final Stack answers = new Stack(1);
	private final KeyedList<String, UnresolvedChoice, AnswerRow> list;
	private final JTextField price = new JTextField();
	private final ChangeCard change = new ChangeCard();
	private final JCheckBox always = new JCheckBox("Always do this");
	private final WrapText ruleText = WrapText.small("", Theme.DETAIL);
	private final JCheckBox past = new JCheckBox();
	private final Stack rule = new Stack(2);
	private final FlatButton apply = FlatButton.primary("Apply", this::apply);
	private final WrapText gone = WrapText.small("Already answered.", Theme.DETAIL);
	private final JComponent[] page;
	private String key;
	private UnresolvedDetail detail;
	private UnresolvedChoice selected;
	private RuleSummary ruleSummary;
	/** Set by Apply until the sale is gone: the one to go to then ("" = back to the list). */
	private String next;
	/** The picked answer can be applied: its change is on screen. */
	private boolean ready;
	/** Going from one question to the next: the old one stays on screen until the new one is read, so nothing blinks. */
	private boolean turning;

	public UnresolvedDetailScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("", nav::back).pager(() -> step(false), () -> step(true));
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		icon.setPreferredSize(new Dimension(36, 32));
		icon.setVerticalAlignment(JLabel.TOP);
		Stack item = new Stack(0).with(name, sale);
		item.setBorder(new EmptyBorder(2, 0, 0, 0));
		price.setFont(Theme.small());
		price.setBorder(Theme.box(Theme.CHIP_EDGE, 0, 4));
		price.getAccessibleContext().setAccessibleName("What each one cost, in gp");
		price.addActionListener(e -> apply());
		price.getDocument().addDocumentListener(new DocumentListener()
		{
			@Override
			public void insertUpdate(DocumentEvent e)
			{
				loadPreview();
			}

			@Override
			public void removeUpdate(DocumentEvent e)
			{
				loadPreview();
			}

			@Override
			public void changedUpdate(DocumentEvent e)
			{
				loadPreview();
			}
		});
		list = new KeyedList<>(answers, UnresolvedChoice::getId, c -> new AnswerRow(), this::bindAnswer);
		for (JCheckBox box : new JCheckBox[]{always, past})
		{
			Ui.check(box);
			box.setForeground(Theme.TEXT);
		}
		always.addActionListener(e -> showRule());
		rule.with(always, ruleText, past);
		page = new JComponent[]{Ui.row(icon, item, null, 4), Ui.row(null, question, sureness, 4), saw, answers, change, rule, apply};
		body.with(page).with(gone);
		bind(null);
	}

	public void show(String key)
	{
		if (key.equals(this.key) && next == null && detail != null)
		{
			refresh();
			return;
		}
		boolean keep = turning;
		turning = false;
		this.key = key;
		next = null;
		detail = null;
		selected = null;
		ruleSummary = null;
		ready = false;
		always.setSelected(false);
		past.setSelected(false);
		price.setText("");
		if (!keep)
		{
			bind(null);
			// not "answered": it is being read
			gone.setVisible(false);
		}
		scrollTop();
		refresh();
	}

	@Override
	public void refresh()
	{
		String k = key;
		if (k != null)
		{
			ctl.load("unresolvedDetail", () -> ctl.sources().getUnresolved().detail(ctl.scope(), k), d ->
			{
				if (k.equals(key))
				{
					loaded(d);
				}
			});
		}
	}

	private void loaded(UnresolvedDetail d)
	{
		String to = next;
		if (d == null && to != null)
		{
			next = null;
			key = null;
			if (to.isEmpty())
			{
				nav.back();
			}
			else
			{
				turnTo(to);
			}
			return;
		}
		if (d != null && d.equals(detail))
		{
			// the ledger may have changed under the same question
			loadPreview();
			return;
		}
		bind(d);
	}

	/** ‹ / ›: the one before or after it in the list's order, without going back to the list. */
	private void step(boolean forward)
	{
		String to = detail == null ? null : forward ? detail.getNext() : detail.getPrevious();
		if (to != null)
		{
			turnTo(to);
		}
	}

	private void turnTo(String to)
	{
		turning = true;
		nav.showUnresolvedDetail(to);
	}

	void bind(UnresolvedDetail d)
	{
		detail = d;
		gone.setVisible(d == null);
		for (JComponent c : page)
		{
			// the rule shows once it is known, see showRule
			if (c != rule || d == null)
			{
				c.setVisible(d != null);
			}
		}
		boolean several = d != null && d.getTotal() > 1;
		header.setPager(several, several && d.getPrevious() != null, several && d.getNext() != null);
		header.setTitle(several ? "Question " + UiFormat.exact(d.getIndex()) + " of " + UiFormat.exact(d.getTotal()) : "To review");
		if (d != null)
		{
			if (ctl.sources().getIcons() != null)
			{
				icon.setIcon(null);
				ctl.sources().getIcons().apply(d.getRow().getItemId(), icon);
			}
			name.segs(Collections.singletonList(Seg.of(d.getRow().getItemName(), Theme.TEXT)));
			// breaks after a dot only: "18 Dec" and an account's name stay whole
			sale.rich(d.getSaleLine().replace(' ', WrapText.NBSP).replace("·" + WrapText.NBSP, "· "));
			question.text(UnresolvedWords.question(d.getRow()));
			sureness.text(UnresolvedWords.sureness(d.getRow()));
			saw.rich(d.getWhatWeSaw());
			String had = selected == null ? null : selected.getId();
			UnresolvedChoice keep = d.getChoices().stream().filter(c -> c.getId().equals(had)).findFirst().orElse(null);
			select(keep != null ? keep : d.getChoices().stream().filter(UnresolvedChoice::isRecommended).findFirst().orElse(null));
			list.update(d.getChoices());
		}
		body.revalidate();
		body.repaint();
	}

	private void bindAnswer(AnswerRow row, UnresolvedChoice c)
	{
		boolean figure = c.getProfit() != null && c.getProfit() != 0;
		boolean plain = !figure && !c.isNeedsInput();
		String without = c.isNeedsInput() ? "type a price" : c.getNote() != null ? c.getNote() : c.getProfit() != null ? "same profit" : "";
		row.field(c.isNeedsInput() ? price : null, PRICE_W, detail.getRow().getQty() == 1 ? "gp" : "each");
		// without a figure what happens to the profit stands in its place, so the right edge always answers "what does it do?"
		row.set(c.getLabel(), plain ? null : c.getNote(), figure ? UiFormat.signedGp(c.getProfit()) : without,
			figure ? Theme.profit(c.getProfit()) : Theme.DETAIL);
		row.setSelected(selected != null && selected.getId().equals(c.getId()));
		row.onPress(() -> pick(c));
	}

	/** The player picks an answer. */
	private void pick(UnresolvedChoice c)
	{
		if (detail == null)
		{
			return;
		}
		select(c);
		list.update(detail.getChoices());
		if (c.isNeedsInput())
		{
			price.requestFocusInWindow();
		}
	}

	private void select(UnresolvedChoice c)
	{
		if (c == null || selected == null || !c.getId().equals(selected.getId()))
		{
			always.setSelected(false);
			past.setSelected(false);
			ruleSummary = null;
		}
		selected = c;
		showRule();
		String k = key;
		if (c != null)
		{
			ctl.load("unresolvedRule", () -> ctl.sources().getUnresolved().rule(ctl.scope(), k, c.getId()), r ->
			{
				if (k.equals(key) && c == selected)
				{
					ruleSummary = r;
					showRule();
				}
			});
		}
		loadPreview();
	}

	private void loadPreview()
	{
		UnresolvedChoice c = selected;
		String k = key;
		ready = false;
		if (c == null || k == null)
		{
			say(detail == null ? "" : "Pick one to see what it changes");
			return;
		}
		String typed = c.isNeedsInput() ? price.getText().trim() : null;
		String of = k + "|" + c.getId() + "|" + typed;
		if (!change.awaits(of))
		{
			apply.disabled("Working it out…");
		}
		ctl.load("unresolvedPreview", () -> ctl.sources().getUnresolved().preview(ctl.scope(), k, c.getId(), typed), p ->
		{
			if (!k.equals(key) || c != selected || typed != null && !typed.equals(price.getText().trim()))
			{
				return;
			}
			if (p != null && !p.getLines().isEmpty())
			{
				ready = true;
				change.show(p, of);
				apply.disabled(null);
			}
			else if (typed == null)
			{
				say("This can't be done any more");
			}
			else
			{
				say(typed.isEmpty() ? "Type a price, like 1.4b or 12,000" : p == null ? "More than an item can cost" : "Not a price. Try 1.4b or 12,000");
			}
		});
	}

	/** Why nothing can be applied, where the change would be. */
	private void say(String text)
	{
		change.say(text);
		apply.disabled(text);
	}

	/** What "always" would do, and the earlier sales it can change too. */
	private void showRule()
	{
		RuleSummary r = ruleSummary;
		rule.setVisible(r != null);
		boolean on = r != null && always.isSelected();
		past.setVisible(on && r.getPastMatches() > 0);
		if (r != null)
		{
			ruleText.rich(r.getText());
			int n = r.getPastMatches();
			past.setText((r.isDismiss() ? "The " + n + " other open " + (n == 1 ? "one" : "ones") : n + " earlier " + (n == 1 ? "sale" : "sales")) + " too"
				+ (r.getPastProfitDelta() == 0 ? "" : ", profit " + UiFormat.signedGp(r.getPastProfitDelta())));
		}
		body.revalidate();
		body.repaint();
	}

	private void apply()
	{
		UnresolvedChoice c = selected;
		if (c == null || detail == null || !ready || next != null)
		{
			return;
		}
		String k = key;
		String typed = c.isNeedsInput() ? price.getText().trim() : null;
		boolean forLater = always.isSelected() && ruleSummary != null;
		boolean earlier = forLater && past.isVisible() && past.isSelected();
		next = detail.getNext() != null ? detail.getNext() : detail.getPrevious() != null ? detail.getPrevious() : "";
		ctl.act(() ->
		{
			ActionResult r = ctl.sources().getActions().applyChoice(ctl.scope(), k, c.getId(), typed, forLater, earlier);
			if (!r.isOk())
			{
				SwingUtilities.invokeLater(() -> next = null);
			}
			return r;
		});
	}

	// ---- tests and renders -----------------------------------------------------------------------------------

	List<String> choiceLabels()
	{
		List<String> out = new ArrayList<>();
		if (detail != null)
		{
			detail.getChoices().forEach(c -> out.add(c.getLabel()));
		}
		return out;
	}

	List<AnswerRow> answers()
	{
		return list.components();
	}

	/** Picks an answer as a click on it does. */
	void choose(String choiceId)
	{
		list.get(choiceId).press();
	}

	JTextField input()
	{
		return price;
	}

	ChangeCard change()
	{
		return change;
	}

	/** Ticks "always". */
	void tickAlways()
	{
		always.setSelected(true);
		showRule();
	}

	boolean isAlways()
	{
		return rule.isVisible() && always.isSelected();
	}

	FlatButton applyButton()
	{
		return apply;
	}

	String shownKey()
	{
		return key;
	}

	String headerText()
	{
		return header.text();
	}
}
