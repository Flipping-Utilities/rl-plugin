package com.flippingutilities.v2.settings;

import com.flippingutilities.model.Option;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.OfferSetupSource;
import com.flippingutilities.v2.ui.offer.OfferSetupModel;
import java.util.List;
import java.util.function.Supplier;

/**
 * The offer setup screen's source over {@link ProfileOptions}: the options list of accountwide.json, which the live
 * loop reads too. A save replaces the whole list and queues the file write on the IO thread; undo puts the previous
 * list back.
 */
public final class ProfileOfferSetup implements OfferSetupSource
{
	private final Supplier<ProfileOptions> options;

	/** @param options the profile options once loaded, else null */
	public ProfileOfferSetup(Supplier<ProfileOptions> options)
	{
		this.options = options;
	}

	@Override
	public Snapshot options()
	{
		ProfileOptions p = options.get();
		return p == null ? null : new Snapshot(OfferSetupModel.rows(p.options()));
	}

	@Override
	public ActionResult save(List<OptionRow> rows)
	{
		ProfileOptions p = options.get();
		if (p == null)
		{
			return ActionResult.failed("Your settings are still loading");
		}
		for (OptionRow r : rows)
		{
			String problem = OfferSetupModel.modifierProblem(r.getModifier());
			if (problem != null)
			{
				return ActionResult.failed(problem);
			}
		}
		List<Option> before = p.options();
		p.setOptions(OfferSetupModel.options(rows));
		return ActionResult.done("Offer setup saved", () -> p.setOptions(before));
	}
}
