package com.flippingutilities.v2.ingame;

/**
 * The Grand Exchange area, for showing the session HUD only there (owner: "only while in the GE"). The GE building
 * and its surroundings in Varrock sit in map region 12598 (x 3136-3199, y 3456-3519); the box below is the building
 * plus its walkways and the bankers/clerks, on the ground floor.
 */
public final class GeArea
{
	public static final int REGION_ID = 12598;
	static final int MIN_X = 3140;
	static final int MAX_X = 3190;
	static final int MIN_Y = 3465;
	static final int MAX_Y = 3515;

	private GeArea()
	{
	}

	public static boolean contains(int x, int y, int plane)
	{
		return plane == 0 && x >= MIN_X && x <= MAX_X && y >= MIN_Y && y <= MAX_Y;
	}

	public static int regionOf(int x, int y)
	{
		return ((x >> 6) << 8) | (y >> 6);
	}
}
