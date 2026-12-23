package com.flippingutilities.v2.ui.model;

import lombok.Value;

/**
 * A fix offered right on a sale of the item page (UX 3.3: fixes in context first).
 */
@Value
public class InlineFix
{
	String suggestionKey;
	/** What we think happened, asked as a question ("One you kept"), or null when nothing fits. */
	String prompt;
	Long effect;
	/** Null without a prompt. */
	String acceptLabel;
	String otherLabel;
}
