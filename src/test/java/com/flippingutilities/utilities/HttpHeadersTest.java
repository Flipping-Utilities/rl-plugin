package com.flippingutilities.utilities;

import com.flippingutilities.jobs.WikiDataFetcherJobAccess;
import com.flippingutilities.v2.settings.BuildInfo;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class HttpHeadersTest {
    @Test
    public void userAgentNamesThePluginVersionAndAContact() {
        assertEquals("FlippingUtilities/1.4.1 (+https://github.com/Flipping-Utilities/rl-plugin)",
            HttpHeaders.userAgent("1.4.1"));
        assertEquals(HttpHeaders.userAgent(BuildInfo.get().version()), HttpHeaders.userAgent());
    }

    @Test
    public void wikiFetcherThreadIsNamedAndDaemon() {
        Thread t = WikiDataFetcherJobAccess.thread(() -> { });
        assertEquals("flipping-wiki-prices", t.getName());
        assertTrue(t.isDaemon());
    }
}
