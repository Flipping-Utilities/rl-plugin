package com.flippingutilities.v2.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.v2.ui.model.Period;
import com.google.gson.Gson;
import org.junit.Test;

public class SidebarViewStateTest
{
	private final Gson gson = new Gson();

	@Test
	public void roundTripsEverythingTheViewsRemember()
	{
		SidebarViewState s = new SidebarViewState();
		s.setTab(SidebarViewState.TAB_PROFIT);
		s.setPeriod(Period.Kind.LAST_30D.name());
		s.setByRecipe(true);
		s.getExpandedWatch().add(11802);
		s.getHiddenBefore().put("1001", 123L);
		s.setWhatsNewSeen(SidebarViewState.WHATS_NEW_VERSION);
		SidebarViewState back = SidebarViewState.fromJson(gson, s.toJson(gson));
		assertEquals(SidebarViewState.TAB_PROFIT, back.getTab());
		assertEquals(Period.Kind.LAST_30D, back.period().getKind());
		assertTrue(back.isByRecipe());
		assertTrue(back.getExpandedWatch().contains(11802));
		assertEquals(Long.valueOf(123L), back.getHiddenBefore().get("1001"));
		assertEquals(SidebarViewState.WHATS_NEW_VERSION, back.getWhatsNewSeen());
	}

	@Test
	public void badOrPartialJsonFallsBackToDefaults()
	{
		assertEquals(SidebarViewState.TAB_TRADE, SidebarViewState.fromJson(gson, "{not json").getTab());
		assertEquals(SidebarViewState.TAB_TRADE, SidebarViewState.fromJson(gson, "").getTab());
		SidebarViewState partial = SidebarViewState.fromJson(gson, "{\"tab\":\"nope\",\"expandedWatch\":null,\"period\":\"BOGUS\"}");
		assertEquals(SidebarViewState.TAB_TRADE, partial.getTab());
		assertNotNull(partial.getExpandedWatch());
		assertNotNull(partial.getHiddenBefore());
		assertNotNull(partial.period());
	}

	@Test
	public void toggleExpandedFlips()
	{
		SidebarViewState s = new SidebarViewState();
		assertTrue(s.toggleExpanded(4151));
		assertTrue(!s.toggleExpanded(4151));
	}
}
