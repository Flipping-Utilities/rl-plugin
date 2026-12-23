package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.ui.OfferText;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.SlotLook;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.SlotState;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/** The states of an offer can be told apart by shape and by colour, and their words can be read. */
public class SlotLookTest
{
	private static final Color BAR = new Color(0x20, 0x1B, 0x15);
	/** How red-green colour blindness sees red, green and blue (Machado et al. 2009, full deuteranopia and protanopia). */
	private static final double[][][] SEEN = {
		{{0.367322, 0.860646, -0.227968}, {0.280085, 0.672501, 0.047413}, {-0.011820, 0.042940, 0.968881}},
		{{0.152286, 1.052583, -0.204868}, {0.114503, 0.786281, 0.099216}, {-0.003882, -0.048116, 1.051998}}};

	private static double distance(double[][] eye, Color a, Color b)
	{
		double sum = 0;
		for (double[] row : eye)
		{
			double d = row[0] * (a.getRed() - b.getRed()) + row[1] * (a.getGreen() - b.getGreen()) + row[2] * (a.getBlue() - b.getBlue());
			sum += d * d;
		}
		return Math.sqrt(sum);
	}

	@Test
	public void everyStateHasItsOwnShape()
	{
		Set<String> shapes = new HashSet<>();
		for (SlotLook l : SlotLook.values())
		{
			BufferedImage im = l.getImage();
			assertTrue(im.getWidth() <= SlotLook.SIZE && im.getHeight() <= SlotLook.SIZE);
			StringBuilder shape = new StringBuilder().append(im.getWidth()).append(':');
			for (int p : im.getRGB(0, 0, im.getWidth(), im.getHeight(), null, 0, im.getWidth()))
			{
				shape.append(p == 0 ? ' ' : 'x');
			}
			assertTrue(l + " looks like another state without its colour", shapes.add(shape.toString()));
		}
	}

	/** The borders of two states next to each other don't look the same to somebody who can't tell red from green. */
	@Test
	public void coloursStayApart()
	{
		SlotLook[] all = {SlotLook.OUTBID, SlotLook.COMPETITIVE, SlotLook.OVERCUT, SlotLook.IDLE, SlotLook.DONE};
		for (SlotLook a : all)
		{
			for (SlotLook b : all)
			{
				if (a != b)
				{
					Arrays.stream(SEEN).forEach(eye -> assertTrue(a + " and " + b + ": " + distance(eye, a.getColor(), b.getColor()),
						distance(eye, a.getColor(), b.getColor()) >= 50));
				}
			}
		}
	}

	@Test
	public void wordsCanBeRead()
	{
		for (SlotLook l : SlotLook.values())
		{
			assertTrue(l + " on the bar", Palette.contrast(l.getText(), BAR) >= 7);
			assertTrue(l + " in the sidebar", Palette.contrast(l.getText(), SlotLook.mix(Theme.CARD, l.getColor(), 0.13)) >= 4.5);
			assertTrue(l + " under the pointer", Palette.contrast(l.getText(), Theme.HOVER) >= 4.5);
		}
		assertTrue(Palette.contrast(Stone.LABEL, Stone.BUTTON.fill) >= 4.5);
		assertTrue(Palette.contrast(Stone.LABEL, Stone.ROW.fill) >= 4.5);
		assertTrue(Palette.contrast(Stone.LABEL, Stone.PRESSED.fill) >= 4.5);
		assertTrue(Palette.contrast(Stone.LABEL_HOVER, Stone.HOVER.fill) >= 4.5);
		assertTrue(Palette.contrast(Color.WHITE, Stone.HOVER.fill) >= 4.5);
		assertTrue(Palette.contrast(Stone.CHOSEN, Stone.PRESSED.fill) >= 4.5);
	}

	/** Money has the colour of its sign, whatever the state: a loss on an overcut offer isn't green. */
	@Test
	public void moneyNeverHasTheColourOfAState()
	{
		for (SlotState state : new SlotState[]{SlotState.COMPETITIVE, SlotState.OVERCUT, SlotState.IDLE, SlotState.DONE})
		{
			SlotRow sell = SlotRow.builder().index(0).state(state).itemId(561).itemName("Nature rune").filledQty(1).totalQty(2).listedPrice(90)
				.marketPrice(118L).profitIfFilled(-162_000L).lastActivityAt(0L).build();
			assertEquals(Theme.LOSS, amount(sell));
			assertEquals(Theme.GAIN, amount(sell.toBuilder().profitIfFilled(162_000L).build()));
			assertEquals("an estimate is neutral", Theme.DETAIL, amount(sell.toBuilder().buy(true).build()));
		}
		for (SlotLook l : SlotLook.values())
		{
			assertNotEquals(Theme.GAIN, l.getText());
			assertNotEquals(Theme.LOSS, l.getText());
		}
	}

	private static Color amount(SlotRow row)
	{
		return SlotFace.of(row, OfferText.of(row, 60_000), true, 60_000, true, true).getFigure().stream()
			.filter(s -> s.getText().contains("162K")).map(Seg::getColor).findFirst().orElse(null);
	}
}
