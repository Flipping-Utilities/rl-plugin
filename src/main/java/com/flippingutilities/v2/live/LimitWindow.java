package com.flippingutilities.v2.live;

import lombok.Value;

/** Units of an item bought in its current 4-hour GE limit window, and when the window ends. */
@Value
public class LimitWindow
{
	long used;
	long resetAt;
}
