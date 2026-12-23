package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.RadioCard;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.RuleSummary;
import com.flippingutilities.v2.ui.model.UnresolvedChoice;
import com.flippingutilities.v2.ui.model.UnresolvedDetail;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.util.ArrayList;
import java.util.List;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JTextField;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/**
 * One sale the plugin can't explain, or one long holding: what is known, the answers with what each does, the exact
 * change the chosen one makes, and the button that makes it. Then the next one comes up.
 * <p>
 * A refresh keeps what the player chose, typed and ticked.
 */
public class UnresolvedDetailScreen extends Screen
{
	private final BackHeader header;
	private final JLabel icon = new JLabel();
	private final Txt name = Txt.regular("", Theme.TEXT);
	private final Txt saleLine = Txt.small("", Theme.DIM);
	private final WrapText saw = WrapText.small("", Theme.TEXT);
	private final Stack choices = new Stack(Theme.GAP);
	private final JTextField input = new JTextField();
	private final Stack inputRow = new Stack(2);
	private final Stack preview = Ui.card(Theme.CARD, null, 4, 6);
	private final JCheckBox always = new JCheckBox();
	private final WrapText ruleText = WrapText.small("", Theme.DIM);
	private final JCheckBox past = new JCheckBox();
	private final Stack rule = new Stack(2);
	private final FlatButton apply = FlatButton.primary("Apply", this::apply);
	private final WrapText gone = WrapText.small("Already answered.", Theme.DIM);
	private String key;
	private UnresolvedDetail detail;
	private UnresolvedChoice selected;
	private RuleSummary ruleSummary;
	/** Set by Apply until the sale is gone: the one to go to then ("" = back to the list). */
	private String next;
	/** The chosen answer can be applied: its change is on screen. */
	private boolean ready;

	public UnresolvedDetailScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("", nav::back).pager(() -> step(false), () -> step(true));
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		icon.setPreferredSize(new Dimension(36, 32));
		body.add(Ui.row(icon, new Stack(0).with(name, saleLine), null, 4));
		body.add(saw);
		body.add(choices);
		input.setFont(Theme.small());
		input.getAccessibleContext().setAccessibleName("What each one cost, in gp");
		input.addActionListener(e -> apply());
		input.getDocument().addDocumentListener(new DocumentListener()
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
		inputRow.with(Txt.small("gp each, like 1.4b or 12,000", Theme.DIM), input);
		body.add(inputRow);
		body.add(preview);
		Ui.check(always);
		always.setForeground(Theme.TEXT);
		always.setText("Always do this");
		always.addActionListener(e -> showRule());
		Ui.check(past);
		past.setForeground(Theme.TEXT);
		rule.with(always, ruleText, past);
		body.add(rule);
		body.add(apply);
		body.add(gone);
		bind(null);
	}

	public void show(String key)
	{
		if (key.equals(this.key) && next == null && detail != null)
		{
			refresh();
			return;
		}
		this.key = key;
		next = null;
		selected = null;
		ruleSummary = null;
		always.setSelected(false);
		past.setSelected(false);
		input.setText("");
		bind(null);
		// not "answered": it is being read
		gone.setVisible(false);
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
				nav.showUnresolvedDetail(to);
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

	/** ‹ / ›: the sale before or after it in the list's order, without going back to the list. */
	private void step(boolean forward)
	{
		String to = detail == null ? null : forward ? detail.getNext() : detail.getPrevious();
		if (to != null)
		{
			nav.showUnresolvedDetail(to);
		}
	}

	void bind(UnresolvedDetail d)
	{
		detail = d;
		for (Component c : body.getComponents())
		{
			c.setVisible((c == gone) == (d == null));
		}
		header.setPager(d != null && d.getTotal() > 1, d != null && d.getPrevious() != null, d != null && d.getNext() != null);
		header.setRight(d == null || d.getTotal() < 2 ? null : UiFormat.exact(d.getIndex()) + " of " + UiFormat.exact(d.getTotal()));
		header.setTitle(d == null ? "To review" : d.getRow().getKind().label);
		if (d != null)
		{
			if (ctl.sources().getIcons() != null)
			{
				icon.setIcon(null);
				ctl.sources().getIcons().apply(d.getRow().getItemId(), icon);
			}
			name.text(d.getRow().getItemName());
			saleLine.text(d.getSaleLine());
			saw.rich(d.getWhatWeSaw());
			choices.removeAll();
			d.getChoices().forEach(c -> choices.add(choiceView(c)));
			String had = selected == null ? null : selected.getId();
			UnresolvedChoice keep = d.getChoices().stream().filter(c -> c.getId().equals(had)).findFirst().orElse(null);
			select(keep != null ? keep : d.getChoices().stream().filter(UnresolvedChoice::isRecommended).findFirst().orElse(null));
		}
		body.revalidate();
		body.repaint();
	}

	private void select(UnresolvedChoice c)
	{
		if (c == null || selected == null || !c.getId().equals(selected.getId()))
		{
			always.setSelected(false);
			past.setSelected(false);
		}
		selected = c;
		choices.repaint();
		inputRow.setVisible(c != null && c.isNeedsInput());
		if (inputRow.isVisible() && input.getText().isEmpty())
		{
			input.requestFocusInWindow();
		}
		ruleSummary = null;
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
			say(detail == null ? "" : "Pick one to see what changes.");
			return;
		}
		String typed = c.isNeedsInput() ? input.getText().trim() : null;
		ctl.load("unresolvedPreview", () -> ctl.sources().getUnresolved().preview(ctl.scope(), k, c.getId(), typed), p ->
		{
			if (!k.equals(key) || c != selected || typed != null && !typed.equals(input.getText().trim()))
			{
				return;
			}
			ready = p != null && !p.getLines().isEmpty();
			if (ready)
			{
				HoldingsScreen.showPreview(preview, p);
			}
			else
			{
				say(p != null ? "Type what each one cost." : typed != null ? "That is more than an item can cost." : "This can't be done any more.");
			}
		});
	}

	private void say(String text)
	{
		preview.removeAll();
		preview.add(WrapText.small(text, Theme.DIM));
		preview.revalidate();
		preview.repaint();
	}

	/** What "always" would do, and the earlier sales it can change too. */
	private void showRule()
	{
		RuleSummary r = ruleSummary;
		rule.setVisible(r != null);
		boolean on = r != null && always.isSelected();
		ruleText.setVisible(on);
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
		String typed = c.isNeedsInput() ? input.getText().trim() : null;
		boolean rule = always.isSelected() && ruleSummary != null;
		boolean earlier = rule && past.isVisible() && past.isSelected();
		next = detail.getNext() != null ? detail.getNext() : detail.getPrevious() != null ? detail.getPrevious() : "";
		ctl.act(() ->
		{
			com.flippingutilities.v2.ui.model.ActionResult r = ctl.sources().getActions().applyChoice(ctl.scope(), k, c.getId(), typed, rule, earlier);
			if (!r.isOk())
			{
				javax.swing.SwingUtilities.invokeLater(() -> next = null);
			}
			return r;
		});
	}

	private RadioCard choiceView(UnresolvedChoice c)
	{
		Stack text = new Stack(0);
		text.add(WrapText.small(c.getLabel(), Theme.TEXT));
		List<Seg> does = new ArrayList<>();
		if (c.getProfit() != null && c.getProfit() != 0)
		{
			does.add(Seg.of("profit ", Theme.DIM));
			does.add(Seg.of(UiFormat.signedGp(c.getProfit()), Theme.profit(c.getProfit())));
		}
		if (c.getNote() != null)
		{
			does.add(Seg.of((does.isEmpty() ? "" : UiFormat.DOT) + c.getNote(), Theme.DIM));
		}
		if (!does.isEmpty())
		{
			text.add(new WrapText(Theme.small(), Theme.DIM).segs(does));
		}
		RadioCard card = new RadioCard(text, () -> selected != null && selected.getId().equals(c.getId()), () -> select(c));
		card.getAccessibleContext().setAccessibleName(c.getLabel());
		return card;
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

	/** Picks an answer as a click on it does. */
	void choose(String choiceId)
	{
		select(detail.getChoices().stream().filter(c -> c.getId().equals(choiceId)).findFirst().get());
	}

	JTextField input()
	{
		return input;
	}

	/** Ticks "always". */
	void tickAlways()
	{
		always.setSelected(true);
		showRule();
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
