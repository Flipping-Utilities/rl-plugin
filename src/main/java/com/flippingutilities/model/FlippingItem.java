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

import com.google.gson.annotations.SerializedName;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.UUID;

/** An item in a 1.x file, with its offers. */
@NoArgsConstructor
@Getter
@Setter
public class FlippingItem
{
	@SerializedName("id")
	private int itemId;

	@SerializedName("name")
	private String itemName;

	@SerializedName("tGL")
	private int totalGELimit;

	@SerializedName("h")
	private HistoryManager history = new HistoryManager();

	@SerializedName("fB")
	private String flippedBy;

	/** Whether 1.x lists the item in its Flipping tab. */
	@SerializedName("vFPI")
	private Boolean validFlippingPanelItem;

	private boolean favorite;

	private String favoriteCode = "1";

	public FlippingItem(int itemId, String itemName, int totalGeLimit, String flippedBy)
	{
		this.itemName = itemName;
		this.itemId = itemId;
		this.totalGELimit = totalGeLimit;
		this.flippedBy = flippedBy;
	}

	/** Gives the offers of files older than the offer ids theirs, as 1.x does when it loads them. */
	public void addMissingIds()
	{
		for (OfferEvent o : history.getCompressedOfferEvents())
		{
			if (o.getUuid() == null)
			{
				o.setUuid(UUID.randomUUID().toString());
			}
		}
	}
}
