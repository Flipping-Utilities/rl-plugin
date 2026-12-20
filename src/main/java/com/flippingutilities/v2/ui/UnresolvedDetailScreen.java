package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.Seg;
import javax.swing.JPanel;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.RadioCard;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.UnresolvedChoice;
import com.flippingutilities.v2.ui.model.UnresolvedDetail;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.util.ArrayList;
import java.util.List;
import com.flippingutilities.v2.ui.model.RuleSummary;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JTextField;
import javax.swing.border.EmptyBorder;

/**
 * One Unresolved sale (mockup 09-E): what we saw, the choices with their effect, a preview of this period's profit
 * and the Unresolved total before/after, then Apply / Skip / Always do this….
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
	private final Stack preview = Ui.card(Theme.CARD, null, 4, 6);
	private final Stack previewLines = new Stack(1);
	private final FlatButton apply = FlatButton.primary("Apply", this::apply);
	private final WrapText gone = WrapText.small("Already sorted out.", Theme.DIM);
	private final FlatButton always = FlatButton.normal("Always do this…", this::toggleRule);
	private final Stack ruleBox = Ui.card(Theme.INFO_BG, Theme.INFO_EDGE, 4, 6);
	private final WrapText ruleText = WrapText.small("", Theme.TEXT);
	private final JCheckBox alsoPast = new JCheckBox();
	private final FlatButton skipButton = FlatButton.normal("Skip", this::skip);
	/** Skip, plus "Always do this…" when a rule exists: equal widths, Skip fills the row when it's alone. */
	private final JPanel secondary = new JPanel(new java.awt.GridLayout(1, 0, 6, 0));
	private final WrapText chosen = WrapText.small("", Theme.TEXT);
	private final WrapText footnote = WrapText.small("\"Always do this\" also answers future sales like this one. Every answer can be undone.", Theme.LIGHT);
	private RuleSummary rule;
	private String key;
	private UnresolvedDetail detail;
	private UnresolvedChoice selected;

	public UnresolvedDetailScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		icon.setPreferredSize(new Dimension(32, 30));
		Stack nameBox = new Stack(0).with(name, saleLine);
		body.add(Ui.row(icon, nameBox, null, 4));
		Stack sawCard = Ui.card(Theme.CARD, null, 5, 6);
		sawCard.add(Txt.small("What we saw", Theme.YELLOW));
		sawCard.add(saw);
		body.add(sawCard);
		body.add(choices);
		input.setFont(Theme.small());
		input.setToolTipText("What it cost, in gp (e.g. 1.4b, 950m, 12,000)");
		body.add(input);
		input.setVisible(false);
		preview.add(chosen);
		preview.add(previewLines);
		body.add(preview);
		body.add(apply);
		secondary.setOpaque(false);
		body.add(secondary);
		layoutSecondary(false);
		ruleBox.add(ruleText);
		alsoPast.setOpaque(false);
		alsoPast.setFont(Theme.small());
		alsoPast.setForeground(Theme.LIGHT);
		ruleBox.add(alsoPast);
		ruleBox.add(FlatButton.primary("Apply and always do this", () -> applyChoice(true)));
		body.add(ruleBox);
		body.add(footnote);
		body.add(gone);
		gone.setVisible(false);
	}

	public void show(String key)
	{
		this.key = key;
		this.selected = null;
		scrollTop();
		refresh();
	}

	@Override
	public void refresh()
	{
		if (key == null)
		{
			return;
		}
		String k = key;
		ctl.load("unresolvedDetail", () -> ctl.sources().getUnresolved().detail(ctl.scope(), k), this::bind);
	}

	void bind(UnresolvedDetail d)
	{
		detail = d;
		boolean present = d != null;
		gone.setVisible(!present);
		for (java.awt.Component c : body.getComponents())
		{
			if (c != gone)
			{
				c.setVisible(present);
			}
		}
		if (!present)
		{
			header.setTitle("Unresolved");
			header.setRight(null);
			body.revalidate();
			return;
		}
		input.setVisible(false);
		ruleBox.setVisible(false);
		header.setTitle(d.getRow().getKind().label);
		header.setRight(d.getIndex() + " of " + d.getTotal());
		if (ctl.sources().getIcons() != null)
		{
			ctl.sources().getIcons().apply(d.getRow().getItemId(), icon);
		}
		name.text(d.getRow().getItemName());
		saleLine.text(d.getSaleLine());
		saw.rich(d.getWhatWeSaw());
		choices.removeAll();
		if (selected == null || d.getChoices().stream().noneMatch(c -> c.getId().equals(selected.getId())))
		{
			selected = d.getChoices().stream().filter(UnresolvedChoice::isRecommended).findFirst()
				.orElse(d.getChoices().isEmpty() ? null : d.getChoices().get(0));
		}
		for (UnresolvedChoice c : d.getChoices())
		{
			choices.add(choiceView(c));
		}
		onSelect();
		body.revalidate();
		body.repaint();
	}

	private void onSelect()
	{
		for (java.awt.Component c : choices.getComponents())
		{
			c.repaint();
		}
		input.setVisible(selected != null && selected.isNeedsInput());
		ruleBox.setVisible(false);
		rule = null;
		layoutSecondary(false);
		apply.setText("Apply");
		chosen.setVisible(selected != null);
		if (selected == null)
		{
			return;
		}
		List<Seg> you = new ArrayList<>();
		you.add(Seg.of("You chose: ", Theme.LIGHT));
		you.addAll(Seg.rich(selected.getLabel().replace("…", ""), Theme.TEXT));
		chosen.segs(you);
		String k = key;
		String choice = selected.getId();
		long now = ctl.sources().now();
		ctl.load("unresolvedPreview", () -> ctl.sources().getUnresolved().preview(ctl.scope(), k, choice, ctl.state().period(), now),
			p -> HoldingsScreen.showPreview(previewLines, p));
		ctl.load("unresolvedRule", () -> ctl.sources().getUnresolved().rule(ctl.scope(), k, choice), this::bindRule);
		body.revalidate();
	}

	private void bindRule(RuleSummary r)
	{
		rule = r;
		layoutSecondary(r != null);
		if (r == null)
		{
			ruleBox.setVisible(false);
			return;
		}
		String past = r.getPastMatches() == 0 ? "No earlier sales match."
			: r.isDismiss() ? r.getPastMatches() + " other open " + (r.getPastMatches() == 1 ? "sale matches" : "sales match") + "."
			: r.getPastMatches() + " earlier " + (r.getPastMatches() == 1 ? "sale matches" : "sales match")
			+ (r.getPastProfitDelta() == 0 ? "." : " (profit " + UiFormat.signedGp(r.getPastProfitDelta()) + " if changed).");
		ruleText.rich(r.getText() + ". " + past);
		int n = r.getPastMatches();
		alsoPast.setText(n == 0 ? "No earlier sales match" : r.isDismiss() ? "Also hide the " + n + " other open " + (n == 1 ? "one" : "ones")
			: "Also apply to " + n + " earlier " + (n == 1 ? "sale" : "sales"));
		alsoPast.setSelected(false);
		alsoPast.setEnabled(n > 0);
		alsoPast.setVisible(true);
		body.revalidate();
	}

	/** Skip alone fills the row; with a rule it shares the row evenly with "Always do this…". The footnote follows the button. */
	private void layoutSecondary(boolean withRule)
	{
		secondary.removeAll();
		secondary.add(skipButton);
		if (withRule)
		{
			secondary.add(always);
		}
		always.setVisible(withRule);
		footnote.setVisible(withRule);
		secondary.revalidate();
		secondary.repaint();
	}

	private void toggleRule()
	{
		ruleBox.setVisible(!ruleBox.isVisible() && rule != null);
		body.revalidate();
		body.repaint();
	}

	/** Render/test hook: "Always do this…" clicked. */
	void openRule()
	{
		toggleRule();
	}

	static String shortLabel(UnresolvedChoice c)
	{
		String l = c.getLabel().replace("…", "");
		if (l.startsWith("It was my "))
		{
			return "use " + l.substring("It was my ".length());
		}
		int colon = l.indexOf(':');
		return (colon > 0 ? l.substring(0, colon) : l).toLowerCase(java.util.Locale.ROOT);
	}

	private void apply()
	{
		applyChoice(false);
	}

	private void applyChoice(boolean always)
	{
		if (selected == null || detail == null)
		{
			return;
		}
		if (selected.isNeedsInput() && input.getText().trim().isEmpty())
		{
			nav.say("Enter a value first");
			input.requestFocusInWindow();
			return;
		}
		String k = key;
		String choice = selected.getId();
		String value = selected.isNeedsInput() ? input.getText().trim() : null;
		boolean past = always && alsoPast.isVisible() && alsoPast.isEnabled() && alsoPast.isSelected();
		ctl.act(() -> ctl.sources().getActions().applyChoice(ctl.scope(), k, choice, value, always, past));
		nav.back();
	}

	private void skip()
	{
		nav.back();
	}

	String headerText()
	{
		return header.text();
	}

	List<String> choiceLabels()
	{
		List<String> out = new ArrayList<>();
		if (detail != null)
		{
			detail.getChoices().forEach(c -> out.add(c.getLabel()));
		}
		return out;
	}

	private RadioCard choiceView(UnresolvedChoice c)
	{
		Stack text = new Stack(0);
		text.add(WrapText.small(c.getLabel(), Theme.TEXT));
		if (c.getEffect() != null)
		{
			text.add(WrapText.small(c.getEffect(), Theme.LIGHT));
		}
		return new RadioCard(text, () -> selected != null && selected.getId().equals(c.getId()), () ->
		{
			selected = c;
			onSelect();
		});
	}
}
