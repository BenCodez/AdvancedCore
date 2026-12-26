package com.bencodez.advancedcore.lifecycle;

import java.util.Objects;
import java.util.concurrent.CompletionStage;

/**
 * A reload's request outcome and actual producer retirement. Cancelling or
 * completing a future obtained from either view does not cancel the producer.
 * Quiescence does not imply successful platform shutdown or native owner close.
 * Quiescence notifications, and disable-result notifications, use the existing
 * CompletableFuture executor so observer code cannot hold lifecycle admission.
 * Normal result callbacks retain the finalization thread; unrelated config
 * callbacks or entered dispatchers may still retain quiescence. Await the
 * quiescence view before treating all producer handoffs as retired.
 * Unconfirmed unpublished-resource cleanup can require retained ownership even
 * after producer quiescence; it must not block the platform disable thread.
 */
public final class UserStorageReloadOperation {
    private final CompletionStage<Void> result;
    private final CompletionStage<Void> quiescence;

    public UserStorageReloadOperation(CompletionStage<Void> result, CompletionStage<Void> quiescence) {
        this.result = Objects.requireNonNull(result, "result").toCompletableFuture().minimalCompletionStage();
        this.quiescence = Objects.requireNonNull(quiescence, "quiescence").toCompletableFuture().minimalCompletionStage();
    }

    public CompletionStage<Void> result() { return result; }
    public CompletionStage<Void> quiescence() { return quiescence; }
}
