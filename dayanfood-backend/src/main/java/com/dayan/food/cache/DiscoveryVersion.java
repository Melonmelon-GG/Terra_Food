package com.dayan.food.cache;

import com.dayan.food.mapper.DiscoveryVersionMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.TimeUnit;

@Service
public class DiscoveryVersion {

    private static final long LOCAL_TTL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final DiscoveryVersionMapper mapper;
    private volatile Snapshot snapshot;

    private record Snapshot(long version, long expiresAtNanos) {}

    public DiscoveryVersion(DiscoveryVersionMapper mapper) {
        this.mapper = mapper;
    }

    // A fresh committed read is essential even when a caller holds a repeatable-read snapshot.
    // Keep a short-lived volatile snapshot to avoid opening a REQUIRES_NEW transaction on every cache hit.
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.READ_COMMITTED)
    public long current() {
        long now = System.nanoTime();
        Snapshot cached = snapshot;
        if (cached != null && now - cached.expiresAtNanos() < 0) {
            return cached.version();
        }
        long latest = mapper.current();
        snapshot = new Snapshot(latest, System.nanoTime() + LOCAL_TTL_NANOS);
        return latest;
    }

    public void invalidateLocal() {
        snapshot = null;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void advance() {
        // Acquire the shared version row last, after business locks, to avoid lock-order cycles.
        // beforeCommit still uses this transaction and rolls back together with its writes.
        var synchronizations = TransactionSynchronizationManager.getSynchronizations();
        if (synchronizations.stream().anyMatch(VersionCommit.class::isInstance)) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new VersionCommit());
    }

    private final class VersionCommit implements TransactionSynchronization {
        @Override
        public void beforeCommit(boolean readOnly) {
            if (!readOnly) {
                if (mapper.advance() != 1) {
                    throw new IllegalStateException("Missing discovery version");
                }
                invalidateLocal();
            }
        }

        @Override
        public void afterCompletion(int status) {
            invalidateLocal();
        }
    }
}
