package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationPreview;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.runtime.V2Runtime;
import java.util.LinkedHashMap;
import java.util.Map;

/** Test access to the setup window's steps for the thread-budget test (another package). Apply is a no-op. */
public final class MigrationWizardProbe
{
	private final MigrationWizard wizard;
	private final V2Runtime rt;
	private String file;

	public MigrationWizardProbe(V2Runtime rt)
	{
		this.rt = rt;
		this.wizard = over(rt, id -> "Item " + id);
		wizard.setSize(300, 640);
	}

	/** The window over a runtime; Apply does nothing. */
	static MigrationWizard over(V2Runtime rt, java.util.function.IntFunction<String> names)
	{
		return new MigrationWizard(new MigrationWizard.Model()
		{
			@Override
			public Map<String, MigrationStatus> statuses()
			{
				return new LinkedHashMap<>(rt.statuses());
			}

			@Override
			public void apply(String file, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carryIn)
			{
			}

			@Override
			public void retry(String file)
			{
			}

			@Override
			public long version()
			{
				return rt.version();
			}
		}, names);
	}

	public void open(String file)
	{
		this.file = file;
		wizard.open(file);
	}

	public void choose(MigrationMode m)
	{
		wizard.choose(m);
	}

	public void preview()
	{
		wizard.choose(MigrationMode.RECALC);
	}

	public void carry()
	{
		wizard.choose(MigrationMode.HYBRID);
	}

	public void tickFirst()
	{
		MigrationStatus s = rt.statuses().get(file);
		if (s != null && s.getPreview() != null && !s.getPreview().getUnsold().isEmpty())
		{
			MigrationPreview.Unsold u = s.getPreview().getUnsold().get(0);
			wizard.tick(u.getItemId(), Pool.FLIP);
		}
	}

	public void showMore()
	{
		wizard.showMore();
	}

	public void poll()
	{
		wizard.refresh(false);
	}

	/** Lays the window out once, as the first paint would. */
	public void layout()
	{
		wizard.doLayout();
		wizard.validate();
	}
}
