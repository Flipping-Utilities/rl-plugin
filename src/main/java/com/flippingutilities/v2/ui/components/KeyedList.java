package com.flippingutilities.v2.ui.components;

import java.awt.Component;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;
import javax.swing.JComponent;

/**
 * Keeps one row component per key inside a container and updates rows in place on refresh: rows keep their
 * expanded state, focus and hover, nothing flickers, and the scroll position doesn't jump. Components are only
 * re-added when the order really changed.
 *
 * @param <K> row key (item id, holding key…)
 * @param <V> row value
 * @param <C> row component
 */
public class KeyedList<K, V, C extends JComponent>
{
	private final JComponent container;
	private final Function<V, K> key;
	private final Function<V, C> create;
	private final BiConsumer<C, V> bind;
	private final Map<K, C> rows = new LinkedHashMap<>();
	/** Components outside this list placed before / after the rows (headers, footers) stay where they are. */
	private int offset;

	public KeyedList(JComponent container, Function<V, K> key, Function<V, C> create, BiConsumer<C, V> bind)
	{
		this.container = container;
		this.key = key;
		this.create = create;
		this.bind = bind;
	}

	/** Index in the container where the rows start. */
	public KeyedList<K, V, C> offset(int offset)
	{
		this.offset = offset;
		return this;
	}

	/** @return true when components were added/removed/reordered (the container needs a relayout) */
	public boolean update(List<V> values)
	{
		Map<K, C> next = new LinkedHashMap<>();
		Map<K, V> byKey = new HashMap<>();
		for (V v : values)
		{
			K k = key.apply(v);
			if (byKey.containsKey(k))
			{
				continue; // duplicate keys would share one component
			}
			byKey.put(k, v);
			C c = rows.get(k);
			if (c == null)
			{
				c = create.apply(v);
			}
			bind.accept(c, v);
			next.put(k, c);
		}
		List<C> wanted = new ArrayList<>(next.values());
		List<Component> current = new ArrayList<>();
		for (C c : rows.values())
		{
			current.add(c);
		}
		boolean changed = !wanted.equals(current) || !inContainerInOrder(wanted);
		if (changed)
		{
			for (C c : rows.values())
			{
				if (!next.containsValue(c))
				{
					container.remove(c);
				}
			}
			for (int i = 0; i < wanted.size(); i++)
			{
				C c = wanted.get(i);
				int at = offset + i;
				if (c.getParent() != container || container.getComponentZOrder(c) != at)
				{
					if (c.getParent() == container)
					{
						// moved, not removed and added again: a row keeps the keyboard focus when it changes place
						container.setComponentZOrder(c, Math.min(at, container.getComponentCount() - 1));
					}
					else
					{
						container.add(c, Math.min(at, container.getComponentCount()));
					}
				}
			}
			container.revalidate();
			container.repaint();
		}
		rows.clear();
		rows.putAll(next);
		return changed;
	}

	private boolean inContainerInOrder(List<C> wanted)
	{
		for (int i = 0; i < wanted.size(); i++)
		{
			C c = wanted.get(i);
			if (c.getParent() != container || container.getComponentZOrder(c) != offset + i)
			{
				return false;
			}
		}
		return true;
	}

	public C get(K k)
	{
		return rows.get(k);
	}

	public int size()
	{
		return rows.size();
	}

	public List<C> components()
	{
		return new ArrayList<>(rows.values());
	}
}
