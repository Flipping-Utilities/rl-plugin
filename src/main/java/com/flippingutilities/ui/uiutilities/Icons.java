package com.flippingutilities.ui.uiutilities;

import com.flippingutilities.controller.FlippingPlugin;
import net.runelite.client.util.ImageUtil;

import javax.swing.ImageIcon;
import java.awt.image.BufferedImage;

/** The images of the login panel. */
public class Icons
{
    public static final ImageIcon DISCORD_ICON_ON = icon("/discordon.png");
    public static final ImageIcon DISCORD_CHEESE = icon("/discord-cheese.png");
    public static final ImageIcon FU_ICON = icon("/graph_icon_green.png");
    public static final ImageIcon KEY = icon("/key.png");
    public static final ImageIcon FLASH = icon("/flash-cheese.png");
    public static final ImageIcon TOGGLE_ON;
    public static final ImageIcon TOGGLE_OFF;

    static
    {
        BufferedImage on = ImageUtil.loadImageResource(FlippingPlugin.class, "/toggle_on.png");
        TOGGLE_ON = new ImageIcon(on);
        TOGGLE_OFF = new ImageIcon(ImageUtil.flipImage(ImageUtil.luminanceScale(ImageUtil.grayscaleImage(on), 0.61f), true, false));
    }

    private Icons()
    {
    }

    private static ImageIcon icon(String resource)
    {
        return new ImageIcon(ImageUtil.loadImageResource(FlippingPlugin.class, resource));
    }
}
