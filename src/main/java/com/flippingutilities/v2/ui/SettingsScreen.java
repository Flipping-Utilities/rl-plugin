package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.SettingRow;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.model.CloudSnapshot;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Graphics;
import java.awt.GridLayout;
import javax.swing.Icon;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;
import net.runelite.client.util.LinkBrowser;

/** Settings: where everything that can be set is, each place with what it holds; help, and what the colours mean. */
public class SettingsScreen extends Screen
{
	static final String DISCORD = "https://discord.gg/GDqVgMH26s";
	static final String GITHUB = "https://github.com/Flipping-Utilities/rl-plugin";
	static final String TWITTER = "https://twitter.com/flippingutils";
	static final String WEBSITE = "https://prices.osrs.cloud";

	private final SettingRow cloud;
	private final SettingRow hotkeys;
	private final SettingRow recipes;
	private final SettingRow where;
	private final WhereGuide guide;

	public SettingsScreen(SidebarController ctl, Nav nav, SidebarHost host)
	{
		super(ctl, nav);
		BackHeader header = new BackHeader("Settings", nav::back);
		header.setRight(host.version());
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD + 2));
		add(header, BorderLayout.NORTH);

		guide = new WhereGuide(ctl, nav);
		guide.setVisible(false);
		where = new SettingRow("Coming from 1.x", "Where everything is now", this::unfold).open(false);
		cloud = new SettingRow("osrs.cloud", "", nav::openCloud);
		hotkeys = new SettingRow("Offer hotkeys", "Keys for prices and quantities", nav::openOfferSetup);
		recipes = new SettingRow("Custom recipes", "Items you make that we don't know", nav::openCustomRecipes);
		body.add(new Stack(2).with(new SettingRow("In-game options", "GE slots, offers, charts, chat, alerts", host::openPluginSettings),
			hotkeys, recipes));
		body.add(Ui.spacer(2));
		body.add(new Stack(2).with(cloud, new SettingRow("Backup and data", "Restore, spreadsheet, delete", nav::openData)));
		body.add(Ui.spacer(2));
		body.add(new Stack(2).with(where, guide, new SettingRow("Help, bugs and ideas", "On our Discord", () -> LinkBrowser.browse(DISCORD)).leaves()));
		JPanel links = Ui.row(link("prices.osrs.cloud", WEBSITE), link("GitHub", GITHUB), link("Twitter", TWITTER), 0);
		links.setBorder(new EmptyBorder(4, 6, 4, 6));
		body.add(links);

		body.add(new SectionHeader("Colours"));
		JPanel colours = new JPanel(new GridLayout(2, 2, 4, 2));
		colours.setOpaque(false);
		colours.setBorder(new EmptyBorder(0, 4, 0, 0));
		colours.add(swatch(24, Theme.GAIN, Theme.LOSS, "Gained, lost"));
		colours.add(swatch(14, Theme.WARN, null, "Needs a look"));
		colours.add(swatch(24, Theme.SELECT, null, "Selected"));
		colours.add(swatch(14, Theme.INFO, null, "Link"));
		body.add(colours);
	}

	private void unfold()
	{
		guide.setVisible(!guide.isVisible());
		where.open(guide.isVisible());
		body.revalidate();
	}

	private static JComponent link(String text, String url)
	{
		FlatButton b = FlatButton.link(text, () -> LinkBrowser.browse(url));
		b.setToolTipText(url);
		return b;
	}

	private static JComponent swatch(int width, Color color, Color second, String text)
	{
		JLabel l = new JLabel(new Icon()
		{
			@Override
			public void paintIcon(Component c, Graphics g, int x, int y)
			{
				g.setColor(color);
				g.fillRect(x + 2, y + 3, 8, 8);
				if (second != null)
				{
					g.setColor(second);
					g.fillRect(x + 12, y + 3, 8, 8);
				}
			}

			@Override
			public int getIconWidth()
			{
				return width;
			}

			@Override
			public int getIconHeight()
			{
				return 14;
			}
		});
		return Ui.row(l, Txt.small(text, Theme.LIGHT), null, 2);
	}

	@Override
	public void refresh()
	{
		CloudSnapshot c = ctl.sources().getCloud().cloud();
		cloud.state(CloudWords.glyph(c), CloudWords.state(c, ctl.sources().now()), CloudWords.attention(c) ? Theme.WARN : Theme.LIGHT);
		hotkeys.setVisible(ctl.sources().getOfferSetup().available());
		recipes.setVisible(ctl.sources().getRecipes().available());
	}

	SettingRow cloudRow()
	{
		return cloud;
	}
}
