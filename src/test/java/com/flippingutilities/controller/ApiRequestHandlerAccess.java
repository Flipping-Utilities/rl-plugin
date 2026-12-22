package com.flippingutilities.controller;

import java.util.concurrent.CompletableFuture;

/** Test access to ApiRequestHandler's package-private helpers. */
public final class ApiRequestHandlerAccess {
    private ApiRequestHandlerAccess() {
    }

    public static <T> CompletableFuture<T> notSignedIn() {
        return ApiRequestHandler.notSignedIn();
    }
}
