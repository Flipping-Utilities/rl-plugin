package com.flippingutilities;

/**
 * JUnit category for tests that take more than a few seconds (corpus replays, multi-client runs, wall-clock and heap
 * budgets). {@code ./gradlew test} skips them; {@code ./gradlew slowTest} runs only them. Tag a class with
 * {@code @Category(SlowTests.class)} when it takes over ~5 s or measures time or heap.
 */
public interface SlowTests
{
}
