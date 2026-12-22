package com.flippingutilities.ui.uiutilities;

import java.time.Duration;
import java.time.Instant;

public class TimeFormatters {
    /**
     * Formats a duration into HH:MM:SS
     *
     * @param duration
     * @return Formatted (HH:MM:SS) string
     */
    public static String formatDuration(Duration duration)
    {
        long seconds = duration.toMillis() / 1000;
        return String.format("%02d:%02d:%02d", seconds / 3600, (seconds % 3600) / 60, (seconds % 60));
    }


    /**
     * Formats an instant into a duration between the parameter and now.
     *
     * @return Formatted (HH:MM:SS) string
     */
    public static String formatDuration(Instant fromInstant)
    {
        return formatDuration(Duration.between(fromInstant, Instant.now()));
    }

    /**
     * Formats the duration between one instant to an end instant.
     *
     * @param startInstant Start of duration
     * @param endInstant   End of duration
     * @return Formatted (HH:MM:SS) string
     */
    public static String formatDuration(Instant startInstant, Instant endInstant)
    {
        return formatDuration(Duration.between(startInstant, endInstant));
    }

    /**
     * Formats a timestamp (epoch seconds) as a compact relative time string.
     * e.g., "5s ago", "2m ago", "3h ago", "4d ago", "2w ago"
     *
     * @param timestamp Epoch timestamp in seconds
     * @return Compact relative time string
     */
    public static String formatTimeAgo(long timestamp)
    {
        long timestampMs = timestamp * 1000;
        long nowMs = System.currentTimeMillis();
        long diffMs = nowMs - timestampMs;

        if (diffMs < 0)
        {
            return "now";
        }

        long seconds = diffMs / 1000;
        long minutes = seconds / 60;
        long hours = minutes / 60;
        long days = hours / 24;

        if (seconds < 60)
        {
            return seconds + "s ago";
        }
        else if (minutes < 60)
        {
            return minutes + "m ago";
        }
        else if (hours < 24)
        {
            return hours + "h ago";
        }
        else if (days < 7)
        {
            return days + "d ago";
        }
        else
        {
            long weeks = days / 7;
            return weeks + "w ago";
        }
    }
}
