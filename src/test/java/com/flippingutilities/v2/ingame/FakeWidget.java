package com.flippingutilities.v2.ingame;

import java.awt.Rectangle;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import net.runelite.api.widgets.Widget;

/** One game widget of a {@link GameScreen}: what the overlays read of it. */
final class FakeWidget
{
	final Rectangle bounds;
	final int type;
	String text = "";
	String[] actions;
	int itemId = -1;
	boolean hidden;
	private final List<FakeWidget> children = new ArrayList<>();
	private Widget[] childProxies;
	final Widget proxy = (Widget) Proxy.newProxyInstance(FakeWidget.class.getClassLoader(), new Class<?>[]{Widget.class}, this::call);

	FakeWidget(Rectangle bounds, int type)
	{
		this.bounds = bounds;
		this.type = type;
	}

	/** A child at a place relative to this widget. */
	FakeWidget child(int x, int y, int w, int h, int type)
	{
		FakeWidget c = new FakeWidget(new Rectangle(bounds.x + x, bounds.y + y, w, h), type);
		children.add(c);
		childProxies = null;
		return c;
	}

	private Object call(Object self, Method m, Object[] args)
	{
		switch (m.getName())
		{
			case "getBounds":
				return new Rectangle(bounds);
			case "isHidden":
			case "isSelfHidden":
				return hidden;
			case "getType":
				return type;
			case "getText":
				return text;
			case "getActions":
				return actions;
			case "getItemId":
				return itemId;
			case "getDynamicChildren":
				if (childProxies == null)
				{
					childProxies = children.stream().map(c -> c.proxy).toArray(Widget[]::new);
				}
				return childProxies;
			case "getChild":
				return (Integer) args[0] < children.size() ? children.get((Integer) args[0]).proxy : null;
			case "getWidth":
				return bounds.width;
			case "getHeight":
				return bounds.height;
			case "hashCode":
				return System.identityHashCode(self);
			case "equals":
				return self == args[0];
			case "toString":
				return "widget " + bounds;
			default:
				throw new UnsupportedOperationException(m.toString());
		}
	}
}
