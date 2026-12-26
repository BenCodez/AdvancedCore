package com.bencodez.advancedcore.api.user.usercache;

import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

import com.bencodez.advancedcore.AdvancedCorePlugin.UserStorageOwner;
import com.bencodez.advancedcore.core.user.runtime.SharedUserDataRuntime;

/**
 * Optional captured MYSQL custody. The embedding producer settles only after its
 * actual mutation and cache reconciliation exit; external dispatch is not delivery.
 * Each continuation enters its own synchronous worker frame, never carrying a
 * thread-owned lock across an asynchronous handoff.
 */
public final class SharedUserStorageOperation {
    private final SharedUserDataRuntime.OperationLease lease;
    SharedUserStorageOperation(SharedUserDataRuntime.OperationLease lease) {
        this.lease = Objects.requireNonNull(lease);
    }
    public UserStorageOwner owner() { return lease.owner(); }
    public <T> T withOwner(Function<UserStorageOwner, T> work) { return lease.withOwner(work); }
    public void complete() { lease.settle(null); }
    public void fail(Throwable failure) { lease.settle(Objects.requireNonNull(failure)); }
    public CompletionStage<Void> completion() { return lease.completion(); }
}
