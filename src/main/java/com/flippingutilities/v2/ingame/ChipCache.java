package com.flippingutilities.v2.ingame;

import com.flippingutilities.model.Option;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.ui.components.Seg;

import java.util.List;
import java.util.Objects;

/**
 * The strip's chips and outcome line, resolved again only when an input changed: a new snapshot (identity), a new
 * offer context (the live loop replaces it on game events and each tick), edited options, settings or preselection.
 * The strip is drawn every frame; its inputs change a few times a second at most. Render thread only.
 */
final class ChipCache
{
	private LiveSnapshot snap;
	private OfferContext ctx;
	private int optionsHash;
	private int optionsSize = -1;
	private ChipResolver.Settings settings;
	private String preselect;
	private ChipResolver.ChipSet set;

	private LiveSnapshot outcomeSnap;
	private OfferContext outcomeCtx;
	private Long outcomePrice;
	private Long outcomeQuantity;
	private List<List<Seg>> outcome;

	/** How many times the chips were resolved (tests). */
	int resolved;

	ChipResolver.ChipSet chipSet(LiveSnapshot snap, OfferContext ctx, List<Option> options, ChipResolver.Settings settings,
								 String preselect)
	{
		// options are edited in place on the EDT (Option is @Data): their hash is a cheap content fingerprint
		int hash = options.hashCode();
		int size = options.size();
		if (set == null || snap != this.snap || ctx != this.ctx || hash != optionsHash || size != optionsSize
			|| settings != this.settings || !Objects.equals(preselect, this.preselect))
		{
			set = ChipResolver.resolve(snap, ctx, options, settings, preselect);
			resolved++;
			this.snap = snap;
			this.ctx = ctx;
			this.optionsHash = hash;
			this.optionsSize = size;
			this.settings = settings;
			this.preselect = preselect;
		}
		return set;
	}

	/** The outcome with the queued or typed price and/or quantity in place of what the setup shows (null: the setup's). */
	List<List<Seg>> outcome(LiveSnapshot snap, OfferContext ctx, Long price, Long quantity)
	{
		if (outcome == null || snap != outcomeSnap || ctx != outcomeCtx || !Objects.equals(price, outcomePrice)
			|| !Objects.equals(quantity, outcomeQuantity))
		{
			OfferContext queued = ctx.toBuilder()
				.price(price != null ? price : ctx.getPrice())
				.quantity(quantity != null ? quantity : ctx.getQuantity())
				.build();
			outcome = ChipResolver.outcome(snap, queued);
			outcomeSnap = snap;
			outcomeCtx = ctx;
			outcomePrice = price;
			outcomeQuantity = quantity;
		}
		return outcome;
	}
}
