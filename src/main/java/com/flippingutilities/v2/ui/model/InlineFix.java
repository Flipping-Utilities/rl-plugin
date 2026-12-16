package com.flippingutilities.v2.ui.model;

import lombok.Value;

/**
 * A fix offered right on a History row (UX 3.3: fixes in context first). Text may mark a type name with braces,
 * "{Kept}", which the UI draws in that type's colour.
 */
@Value
public class InlineFix
{
	String suggestionKey;
	String prompt;
	Long effect;
	String acceptLabel;
	String otherLabel;
}
