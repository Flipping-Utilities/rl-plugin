package com.flippingutilities.model;

import com.google.gson.Gson;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** The options list is edited on the EDT while the client and AWT threads iterate it. */
public class AccountWideOptionsTest
{
	@Test
	public void loadedOptionsAreCopyOnWrite()
	{
		String json = "{\"options\":[{\"key\":\"p\",\"property\":\"wiki buy\",\"modifier\":\"+0\",\"isQuantityOption\":false}],\"sections\":[]}";
		AccountWideData data = new Gson().fromJson(json, AccountWideData.class);
		data.setDefaults();
		assertTrue(data.getOptions() instanceof CopyOnWriteArrayList);
		assertEquals("wiki buy", data.getOptions().get(0).getProperty());

		// an iteration in progress is not broken by an edit
		Iterator<Option> it = data.getOptions().iterator();
		data.getOptions().add(0, Option.defaultPriceOption());
		while (it.hasNext())
		{
			it.next();
		}
	}

	@Test
	public void setterAndNullStayCopyOnWrite()
	{
		AccountWideData data = new AccountWideData();
		assertTrue(data.getOptions() instanceof CopyOnWriteArrayList);
		data.setOptions(new ArrayList<>(Collections.singletonList(Option.defaultQuantityOption())));
		assertTrue(data.getOptions() instanceof CopyOnWriteArrayList);
		assertEquals(1, data.getOptions().size());

		AccountWideData nulls = new Gson().fromJson("{\"options\":null}", AccountWideData.class);
		nulls.setDefaults();
		assertTrue(nulls.getOptions() instanceof CopyOnWriteArrayList);
		assertTrue("defaults filled in", nulls.getOptions().size() > 0);
	}
}
