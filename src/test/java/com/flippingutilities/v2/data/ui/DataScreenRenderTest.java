package com.flippingutilities.v2.data.ui;

import java.io.File;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.assertTrue;

/** Regenerates the W9 offscreen renders (docs/v2/renders/w9 with -Dfu.renders) and checks each one draws. */
public class DataScreenRenderTest
{
	@Test
	public void rendersEveryState() throws Exception
	{
		File dir = new File(System.getProperty("fu.renders", "build/renders/w9"));
		List<File> files = DataScreenPreview.renderAll(dir);
		for (File f : files)
		{
			assertTrue(f + " written", f.length() > 1000);
		}
	}
}
