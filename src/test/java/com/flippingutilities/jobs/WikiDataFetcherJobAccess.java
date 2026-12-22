package com.flippingutilities.jobs;

/** Test access to WikiDataFetcherJob's package-private helpers. */
public final class WikiDataFetcherJobAccess {
    private WikiDataFetcherJobAccess() {
    }

    public static Thread thread(Runnable r) {
        return WikiDataFetcherJob.thread(r);
    }
}
