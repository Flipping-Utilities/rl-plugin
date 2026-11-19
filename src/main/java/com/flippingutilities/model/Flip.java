/*
 * Copyright (c) 2020, Belieal <https://github.com/Belieal>
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package com.flippingutilities.model;

import lombok.EqualsAndHashCode;
import lombok.Data;

import java.time.Instant;

/**
 * This class represents a flip to be made in the history panel.
 */
@Data
public class Flip
{
	/**
	 * Average price paid per item. It is a double because a flip can consume several buys at
	 * different prices, and truncating that average misstates the profit of cheap items.
	 */
	double buyPrice;
	/**
	 * Average post-tax price received per item, kept exact for the same reason.
	 */
	double sellPrice;
	long quantity;
	Instant time;
	boolean marginCheck;
	boolean ongoing;
	/**
	 * GE tax paid per item by the sell offer of this flip. Informational only (it isn't used by the legacy
	 * calculation, whose sellPrice is already post-tax); it lets the legacy flips be expressed as pre-tax totals plus
	 * tax, see {@link com.flippingutilities.flips.FlipCalculator}.
	 */
	@EqualsAndHashCode.Exclude
	long sellTaxPerItem;
	/**
	 * Time of the earliest buy that funds this flip (the sell's time when no buy does). Informational, like
	 * {@link #sellTaxPerItem}.
	 */
	@EqualsAndHashCode.Exclude
	Instant openedAt;

	public Flip(double buyPrice, double sellPrice, long quantity, Instant time, boolean marginCheck, boolean ongoing)
	{
		this.buyPrice = buyPrice;
		this.sellPrice = sellPrice;
		this.quantity = quantity;
		this.time = time;
		this.marginCheck = marginCheck;
		this.ongoing = ongoing;
	}

	Flip withSellTaxPerItem(long taxPerItem)
	{
		this.sellTaxPerItem = taxPerItem;
		return this;
	}

	Flip withOpenedAt(Instant openedAt)
	{
		this.openedAt = openedAt;
		return this;
	}
}
