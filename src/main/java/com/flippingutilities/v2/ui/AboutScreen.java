package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import javax.swing.JLabel;
import javax.swing.border.EmptyBorder;
import net.runelite.client.util.LinkBrowser;

/**
 * About (B5): the community links that used to sit in the header, settings shortcuts, the switch back to the classic
 * sidebar, and a legend of the slot state shapes.
 */
public class AboutScreen extends Screen
{
	static final String DISCORD = "https://discord.gg/GDqVgMH26s";
	static final String GITHUB = "https://github.com/Flipping-Utilities/rl-plugin";
	static final String TWITTER = "https://twitter.com/flippingutils";
	static final String WEBSITE = "https://prices.osrs.cloud";

	private final SidebarHost host;
	private final Txt version = Txt.small("", Theme.DIM);

	public AboutScreen(SidebarController ctl, Nav nav, SidebarHost host)
	{
		super(ctl, nav);
		this.host = host;
		BackHeader header = new BackHeader("About", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);

		body.add(new Stack(0).with(Txt.regular("Flipping Utilities", Theme.TEXT), version));
		body.add(WrapText.small("Tracks your GE offers, flips, recipes and investments, and locks profit per sale.", Theme.LIGHT));

		body.add(new SectionHeader("Community"));
		body.add(link("Discord: help, ideas, bug reports", DISCORD));
		body.add(link("GitHub: source and issues", GITHUB));
		body.add(link("Twitter: updates", TWITTER));
		body.add(link("prices.osrs.cloud: prices and charts", WEBSITE));

		body.add(new SectionHeader("Settings"));
		body.add(WrapText.small("All options: RuneLite settings (wrench) -> Flipping Utilities.", Theme.LIGHT));
		body.add(FlatButton.normal("osrs.cloud account…", host::openProfile));
		body.add(FlatButton.normal("Data, export and backup…", host::openData));
		body.add(FlatButton.ghost("Use the classic sidebar", host::useClassicSidebar));
		body.add(WrapText.small("The classic sidebar shows the same data the 1.x way. You can come back from its settings.", Theme.DIM));

		body.add(new SectionHeader("Slot shapes"));
		body.add(legend(Glyph.CHECK, Theme.GREEN, "competitive: your price is best"));
		body.add(legend(Glyph.OUTBID, Theme.RED, "outbid, by how much"));
		body.add(legend(Glyph.PAUSE, Theme.YELLOW, "idle for a while, no fills"));
		body.add(legend(Glyph.DONE, Theme.CYAN, "done: collect it"));
		body.add(WrapText.small("B / S chip = buy or sell side. Profit shows + or -, unknown shows a dash.", Theme.DIM));
	}

	private static FlatButton link(String text, String url)
	{
		FlatButton b = FlatButton.link(text, () -> LinkBrowser.browse(url)).alignLeft();
		b.setToolTipText(url);
		return b;
	}

	private static javax.swing.JPanel legend(Glyph glyph, Color color, String text)
	{
		JLabel l = new JLabel(glyph.icon(12, color));
		l.setPreferredSize(new Dimension(18, 16));
		return Ui.row(l, Txt.small(text, Theme.LIGHT), null, 2);
	}

	@Override
	public void refresh()
	{
		version.text("Version " + host.version());
	}
}
