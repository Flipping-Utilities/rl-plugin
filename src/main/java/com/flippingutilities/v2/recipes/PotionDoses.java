package com.flippingutilities.v2.recipes;

import java.util.Collections;
import java.util.List;

/** The doses of one potion (decants are generated from these, and detectors use them for dose arithmetic). */
public final class PotionDoses
{
	private String name;
	private List<Dose> doses;

	/** For Gson. */
	PotionDoses()
	{
	}

	public PotionDoses(String name, List<Dose> doses)
	{
		this.name = name;
		this.doses = doses;
	}

	public String getName()
	{
		return name;
	}

	public List<Dose> getDoses()
	{
		return doses == null ? Collections.emptyList() : Collections.unmodifiableList(doses);
	}

	public static final class Dose
	{
		private int id;
		private int dose;

		/** For Gson. */
		Dose()
		{
		}

		public Dose(int id, int dose)
		{
			this.id = id;
			this.dose = dose;
		}

		public int getId()
		{
			return id;
		}

		public int getDose()
		{
			return dose;
		}
	}
}
