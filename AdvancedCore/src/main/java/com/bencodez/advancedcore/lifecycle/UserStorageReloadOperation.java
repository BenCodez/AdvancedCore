package com.bencodez.advancedcore.lifecycle;

import java.util.Objects;
import java.util.concurrent.CompletionStage;

/**
 * A reload's request outcome and actual producer retirement. Cancelling or
 * completing a future obtained from either view does not cancel the producer.
 * Quiescence does not imply successful platform shutdown or native owner close.
 * Quiescence notifications, and disable-result notifications, use the existing
 * CompletableFuture executor so observer code cannot hold lifecycle admission.
 * Normal result callbacks retain the producer completion thread after its
 * storage custody has retired. Consumer callback bodies are not producer work.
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
