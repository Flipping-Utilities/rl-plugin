package com.flippingutilities.v2.selfcheck;

import com.flippingutilities.v2.settings.BuildInfo;

/**
 * The "Self-check report" setting. A three-way choice rather than a checkbox, because RuneLite saves defaults to the
 * profile on first run: a boolean defaulting to "on in beta builds" would stay on after a tester moves to the Hub
 * release. {@link #BETA_ONLY} keeps meaning "on only while this is a beta build".
 */
public enum SelfCheckMode
{
	BETA_ONLY("Beta builds only"),
	ON("On"),
	OFF("Off");

	private final String label;

	SelfCheckMode(String label)
	{
		this.label = label;
	}

	public boolean enabled(BuildInfo build)
	{
		switch (this)
		{
			case ON:
				return true;
			case BETA_ONLY:
				return build != null && build.isBeta();
			default:
				return false;
		}
	}

	@Override
	public String toString()
	{
		return label;
	}
}
