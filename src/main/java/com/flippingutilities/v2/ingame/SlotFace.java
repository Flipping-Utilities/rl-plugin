package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.ui.OfferText;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.SlotLook;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.SlotState;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import lombok.Value;

/**
 * What the plugin adds to a GE slot, in the sidebar's words and figures ({@link OfferText}): the state's shape and the time
 * since the last fill in the slot's title, and on its progress bar how far the wiki price moved past the offer, or what the
 * offer makes.
 */
@Value
class SlotFace
{
	SlotLook look;
	/** "4m" since the last fill, or empty. */
	Seg corner;
	/** "by 12.0K", "+972K if sold", "est +21.0M", "made +1.01M", "missing buy"; may be empty. */
	List<Seg> figure;
	boolean reprice;

	/**
	 * @param showFigure  the figure on the bar is wanted
	 * @param showReprice the Re-price button is
	 */
	static SlotFace of(SlotRow row, OfferText t, boolean canReprice, long now, boolean showFigure, boolean showReprice)
	{
		boolean outbid = row.getState() == SlotState.OUTBID;
		SlotLook look = t.getLook();
		String time = !showFigure || row.getLastActivityAt() == null ? "" : UiFormat.duration(now - row.getLastActivityAt());
		Seg corner = Seg.of(time, row.getState() == SlotState.IDLE ? look.getText() : Theme.DETAIL);
		String old = OfferText.oldPrice(row, now);
		Seg past = old == null ? Seg.of("by " + UiFormat.gp(row.getOutbidBy()), look.getText()) : Seg.of(old, Theme.WARN);
		boolean reprice = outbid && showReprice && canReprice;
		List<Seg> figure = !showFigure ? Collections.emptyList() : outbid ? Collections.singletonList(past) : t.getFigure();
		if (showFigure && !outbid && !row.isBuy() && row.getState() != SlotState.DONE && row.getProfitIfFilled() != null)
		{
			// the sidebar says so above its list
			figure = new ArrayList<>(figure);
			figure.add(Seg.of(" if sold", Theme.DETAIL));
		}
		return new SlotFace(look, corner, figure, reprice);
	}
}
