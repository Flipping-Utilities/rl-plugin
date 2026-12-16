package com.flippingutilities.v2.ingame;

import org.junit.Test;

import java.io.File;
import java.util.List;

import static org.junit.Assert.assertTrue;

/** Regenerates the W11 offscreen renders (docs/v2/renders/w11) and checks each surface draws without failing. */
public class InGameRenderTest
{
	@Test
	public void rendersEverySurface() throws Exception
	{
		File dir = new File(System.getProperty("fu.renders", "build/renders/w11"));
		List<File> files = InGamePreview.renderAll(dir);
		for (File f : files)
		{
			assertTrue(f + " written", f.length() > 1000);
		}
	}
}
