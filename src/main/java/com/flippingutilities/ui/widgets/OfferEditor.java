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

package com.flippingutilities.ui.widgets;

import com.flippingutilities.utilities.Constants;

/**
 * What is left of the 1.x chatbox offer editor. Its red "set to your insta buy/sell" lines came from margin checks,
 * which 2.0 removes; the price/quantity chips of {@code com.flippingutilities.v2.ingame.OfferSetupStripOverlay}
 * replace them, and {@code GeClient.setPromptValue} is now the single place that types into the GE prompt.
 * <p>
 * Automation boundary (unchanged from 1.x, now documented): the plugin only ever sets the text of a GE prompt the
 * user opened, in response to the user's own key press or click on one of its widgets. It never presses Enter,
 * clicks, opens menus or submits offers.
 */
public final class OfferEditor {
    private OfferEditor() {
    }

    public static boolean isNumericInputMode(int inputMode) {
        return inputMode == Constants.MESLAYER_MODE_INT_INPUT || inputMode == Constants.MESLAYER_MODE_LONG_INPUT;
    }
}
