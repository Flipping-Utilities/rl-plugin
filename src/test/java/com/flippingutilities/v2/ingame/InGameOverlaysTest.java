package com.flippingutilities.v2.ingame;

import com.flippingutilities.FlippingConfig;
import com.flippingutilities.ui.uiutilities.GeSpriteLoader;
import com.flippingutilities.ui.widgets.SlotStateDrawer;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.ui.OfferText;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.SlotState;
import java.awt.Canvas;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.MouseEvent;
import java.util.Arrays;
import java.util.stream.Collectors;
import net.runelite.api.GameState;
import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The real overlays over a rebuilt game screen ({@link GameScreen}): what they draw and which clicks they take. */
public class InGameOverlaysTest
{
	private static final FlippingConfig DEFAULTS = new FlippingConfig()
	{
	};

	private final GameArt art = new GameArt(null);

	@Test
	public void everySceneDraws()
	{
		InGameRenders.shots(art).forEach((name, shot) -> assertNotNull(name, shot.get()));
	}

	@Test
	public void floatingProfitHasTheColourOfAStackOfThatManyCoins()
	{
		assertEquals(FloatingProfitOverlay.STACK_YELLOW, FloatingProfitOverlay.color(0));
		assertEquals(FloatingProfitOverlay.STACK_YELLOW, FloatingProfitOverlay.color(99_999));
		assertEquals(FloatingProfitOverlay.STACK_WHITE, FloatingProfitOverlay.color(100_000));
		assertEquals(FloatingProfitOverlay.STACK_WHITE, FloatingProfitOverlay.color(9_999_999));
		assertEquals(FloatingProfitOverlay.STACK_GREEN, FloatingProfitOverlay.color(10_000_000));
		assertEquals(FloatingProfitOverlay.STACK_GREEN, FloatingProfitOverlay.color(Long.MAX_VALUE));
		assertEquals("a loss is red whatever its size", Palette.DARK.loss, FloatingProfitOverlay.color(-1));
		assertEquals(Palette.DARK.loss, FloatingProfitOverlay.color(-20_000_000));
	}

	private GameScreen slots(FlippingConfig config)
	{
		return new GameScreen(art, null, false, InGameScenes.working(System.currentTimeMillis()), config).slots(InGameRenders::border, InGameScenes.IDLE);
	}

	private static MouseEvent press(Point at, int button)
	{
		return new MouseEvent(new Canvas(), MouseEvent.MOUSE_PRESSED, 0, 0, at.x, at.y, 1, false, button);
	}

	@Test
	public void repriceTakesOnlyALeftClickOnItsButton()
	{
		GameScreen s = slots(DEFAULTS);
		SlotStatusOverlay o = new SlotStatusOverlay(s.loop, s.client);
		Rectangle b = SlotRenderer.reprice(s.slotBounds(3));
		Point on = new Point(b.x + 5, b.y + 5);
		s.mouse = on;
		o.render(s.g);
		assertFalse("the game's menu still opens", o.mousePressed(press(on, MouseEvent.BUTTON3)).isConsumed());
		assertFalse("the slot still opens", o.mousePressed(press(new Point(b.x + 5, b.y - 20), MouseEvent.BUTTON1)).isConsumed());
		s.menuOpen = true;
		o.render(s.g);
		assertFalse("a menu over the button gets the click", o.mousePressed(press(on, MouseEvent.BUTTON1)).isConsumed());
		assertFalse(s.loop.isArmed(3, InGameScenes.WHIP));
		s.menuOpen = false;
		o.render(s.g);
		assertTrue(o.mousePressed(press(on, MouseEvent.BUTTON1)).isConsumed());
		assertTrue(s.loop.isArmed(3, InGameScenes.WHIP));
	}

	@Test
	public void nothingIsPressableAfterLoggingOut()
	{
		GameScreen s = slots(DEFAULTS);
		SlotStatusOverlay o = new SlotStatusOverlay(s.loop, s.client);
		Rectangle b = SlotRenderer.reprice(s.slotBounds(3));
		s.mouse = new Point(b.x + 5, b.y + 5);
		o.render(s.g);
		s.state = GameState.LOGIN_SCREEN;
		o.render(s.g);
		assertFalse(o.mousePressed(press(s.mouse, MouseEvent.BUTTON1)).isConsumed());
	}

	@Test
	public void theSessionBoxGivesWayToTheWindow()
	{
		GameScreen s = slots(DEFAULTS);
		SessionHudOverlay hud = new SessionHudOverlay(s.loop, s.client);
		hud.setBounds(new Rectangle(8, 8, 0, 0));
		assertNull("the window lies over it in fixed mode", hud.render(s.g));
		assertNull("and it stays away", hud.render(s.g));
		GameScreen open = new GameScreen(art, null, false, s.snap, DEFAULTS);
		assertNotNull(new SessionHudOverlay(open.loop, open.client).render(open.g));
	}

	@Test
	public void switchedOffNothingIsDrawn()
	{
		GameScreen s = slots(new FlippingConfig()
		{
			@Override
			public boolean slotStatusEnabled()
			{
				return false;
			}

			@Override
			public boolean sessionHudEnabled()
			{
				return false;
			}
		});
		int[] before = s.image.getRGB(0, 0, 765, 503, null, 0, 765);
		s.mouse = new Point(s.slotBounds(3).x + 60, s.slotBounds(3).y + 60);
		new SlotStatusOverlay(s.loop, s.client).render(s.g);
		new SessionHudOverlay(s.loop, s.client).render(s.g);
		assertArrayEquals(before, s.image.getRGB(0, 0, 765, 503, null, 0, 765));
	}

	@Test
	public void theFigureAndRepriceSwitchOffOnTheirOwn()
	{
		long now = System.currentTimeMillis();
		SlotView v = InGameScenes.working(now).slot(3);
		SlotRow row = SlotRow.of(v, now, InGameScenes.IDLE);
		OfferText t = OfferText.of(row, now);
		SlotFace bare = SlotFace.of(row, t, true, now, false, false);
		assertTrue(bare.getFigure().isEmpty());
		assertEquals("", bare.getCorner().getText());
		assertFalse(bare.isReprice());
		SlotFace figure = SlotFace.of(row, t, true, now, true, false);
		assertEquals("by 12.0K", figure.getFigure().stream().map(Seg::getText).collect(Collectors.joining()));
		assertFalse(figure.isReprice());
	}

	/** Every state has its own border, except an offer without a wiki price: that keeps the game's. */
	@Test
	public void bordersFollowTheSidebarsStates()
	{
		assertEquals(GeSpriteLoader.Border.OUTBID, SlotStateDrawer.border(SlotState.OUTBID));
		assertEquals(GeSpriteLoader.Border.IDLE, SlotStateDrawer.border(SlotState.IDLE));
		assertEquals(GeSpriteLoader.Border.DONE, SlotStateDrawer.border(SlotState.DONE));
		assertEquals(GeSpriteLoader.Border.COMPETITIVE, SlotStateDrawer.border(SlotState.COMPETITIVE));
		assertEquals(GeSpriteLoader.Border.OVERCUT, SlotStateDrawer.border(SlotState.OVERCUT));
		assertNull(SlotStateDrawer.border(SlotState.UNKNOWN));
		assertEquals("no two share a sprite", 60, Arrays.stream(GeSpriteLoader.Border.values()).flatMap(b -> b.childToSpriteId.values().stream()).distinct().count());
		String box = "selected_item_box.png";
		assertNotEquals(GeSpriteLoader.Border.OUTBID.image(box).getRGB(20, 18), GeSpriteLoader.Border.DONE.image(box).getRGB(20, 18));
	}
}
