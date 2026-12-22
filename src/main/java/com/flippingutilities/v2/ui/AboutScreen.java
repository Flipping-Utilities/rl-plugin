package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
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
	private final FlatButton offerSetup;
	private final FlatButton recipes;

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
		body.add(FlatButton.outline("osrs.cloud account…", host::openProfile));
		body.add(FlatButton.outline("Data, export and backup…", host::openData));
		offerSetup = FlatButton.outline("Offer setup hotkeys…", nav::openOfferSetup);
		offerSetup.setToolTipText("The price and quantity hotkeys of the GE offer setup");
		body.add(offerSetup);
		recipes = FlatButton.outline("Custom recipes…", nav::openCustomRecipes);
		recipes.setToolTipText("Your own recipes, for what the catalog lacks");
		body.add(recipes);
		body.add(FlatButton.ghost("Use the classic sidebar", host::useClassicSidebar));
		body.add(WrapText.small("The classic sidebar is the 1.x layout, with the same data. You can come back from its settings.", Theme.DIM));

		body.add(new SectionHeader("What the colours mean"));
		body.add(swatch(Theme.GAIN, "green / red: money gained or lost"));
		body.add(swatch(Theme.WARN, "amber: needs a look (outbid, idle…)"));
		body.add(swatch(Theme.INFO, "blue: information and links"));
		body.add(swatch(Theme.SELECT, "orange line: what you selected"));
		body.add(swatch(Theme.NEUTRAL, "grey / white: states and everything else"));
		body.add(WrapText.small("Charts use their own line colours, named in each chart's legend.", Theme.DIM));
	}

	private static FlatButton link(String text, String url)
	{
		FlatButton b = FlatButton.link(text, () -> LinkBrowser.browse(url)).alignLeft();
		b.setToolTipText(url);
		return b;
	}

	private static javax.swing.JPanel swatch(Color color, String text)
	{
		JLabel l = new JLabel(new javax.swing.Icon()
		{
			@Override
			public void paintIcon(java.awt.Component c, java.awt.Graphics g, int x, int y)
			{
				g.setColor(color);
				g.fillRect(x + 2, y + 3, 8, 8);
			}

			@Override
			public int getIconWidth()
			{
				return 12;
			}

			@Override
			public int getIconHeight()
			{
				return 14;
			}
		});
		l.setPreferredSize(new Dimension(14, 16));
		return Ui.row(l, WrapText.small(text, Theme.LIGHT), null, 2);
	}

	@Override
	public void refresh()
	{
		version.text("Version " + host.version());
		offerSetup.setVisible(ctl.sources().getOfferSetup().available());
		recipes.setVisible(ctl.sources().getRecipes().available());
	}
}
