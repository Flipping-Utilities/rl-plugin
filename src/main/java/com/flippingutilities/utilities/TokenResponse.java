package com.flippingutilities.utilities;

import lombok.Data;

@Data
public class TokenResponse {
    @lombok.ToString.Exclude
    String access_token;
}
