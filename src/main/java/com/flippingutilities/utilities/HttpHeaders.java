package com.flippingutilities.utilities;

import com.flippingutilities.v2.settings.BuildInfo;

/**
 * Headers every HTTP request of the plugin sends. One User-Agent with the plugin version and a contact URL, so the
 * wiki, papi and osrs.cloud can tell plugin versions apart and reach the maintainers (the wiki asks for a descriptive
 * User-Agent with contact details).
 */
public final class HttpHeaders
{
    public static final String USER_AGENT_HEADER = "User-Agent";
    public static final String CONTACT = "https://github.com/Flipping-Utilities/rl-plugin";

    private static volatile String userAgent;

    private HttpHeaders()
    {
    }

    /** {@code FlippingUtilities/<version> (+<contact>)}. */
    public static String userAgent()
    {
        String ua = userAgent;
        if (ua == null)
        {
            ua = userAgent = userAgent(BuildInfo.get().version());
        }
        return ua;
    }

    public static String userAgent(String version)
    {
        return "FlippingUtilities/" + version + " (+" + CONTACT + ")";
    }
}
