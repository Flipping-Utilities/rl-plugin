package com.flippingutilities.utilities;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import net.runelite.api.GrandExchangeOfferState;

import java.util.Date;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class SlotState {
    public static final transient String DATE_FORMAT = "YYYY-MM-dd'T'HH:mm:ss.sssZ";
    private Boolean isBuyOffer;
    private Integer itemId;
    private Integer filledQty;
    private Date lastFilledTime;
    private int index;
    private String state;
    private Integer offerQty;
    private Long offerPrice;
    private Long filledPrice;
    private Date offerCreationTime;

    public static String convertStateEnum(GrandExchangeOfferState grandExchangeOfferState) {
        switch (grandExchangeOfferState) {
            case SOLD:
            case BOUGHT:
                return "FILLED";
            case BUYING:
            case SELLING:
                return "ACTIVE";
            case CANCELLED_BUY:
            case CANCELLED_SELL:
                return "CANCELLED";
            default:
                return "EMPTY";
        }
    }

    /**
     * GSON will exclude null fields when serializing objects
     */
    public static SlotState createEmptySlot(int index) {
        SlotState emptySlot = new SlotState();
        emptySlot.index = index;
        return emptySlot;
    }
}


