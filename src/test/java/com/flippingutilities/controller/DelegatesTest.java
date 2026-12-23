package com.flippingutilities.controller;

import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.UnresolvedSource;
import com.flippingutilities.v2.ui.unresolved.UnresolvedSidebar;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

/**
 * Every sidebar interface method reaches the ledger through the plugin's wrappers. One with a default compiles without
 * being forwarded and then quietly does nothing: "Delete this trade" listed no trades, and a star's search code was
 * never offered.
 */
public class DelegatesTest
{
	@Test
	public void everyMethodIsForwarded()
	{
		assertEquals("ledger", Collections.emptyList(), missing(LedgerSource.class, Delegates.ledger(() -> null)));
		assertEquals("actions", Collections.emptyList(), missing(SidebarActions.class, Delegates.actions(() -> null)));
		assertEquals("unresolved", Collections.emptyList(), missing(UnresolvedSource.class, Delegates.unresolved(() -> null)));
	}

	@Test
	public void theUnresolvedLayerForwardsThemToo()
	{
		UnresolvedSidebar s = new UnresolvedSidebar(null, null, UnresolvedSidebar.Options.builder().build());
		assertEquals("ledger", Collections.emptyList(), missing(LedgerSource.class, s.ledger(Delegates.ledger(() -> null))));
		assertEquals("actions", Collections.emptyList(), missing(SidebarActions.class, s.actions(Delegates.actions(() -> null))));
	}

	private static List<String> missing(Class<?> api, Object wrapper)
	{
		List<String> out = new ArrayList<>();
		for (Method m : api.getMethods())
		{
			if (Modifier.isStatic(m.getModifiers()))
			{
				continue;
			}
			boolean there = Arrays.stream(wrapper.getClass().getDeclaredMethods())
				.anyMatch(x -> x.getName().equals(m.getName()) && Arrays.equals(x.getParameterTypes(), m.getParameterTypes()));
			if (!there)
			{
				out.add(m.getName());
			}
		}
		return out;
	}
}
