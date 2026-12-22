package com.dayan.food.cache;

import com.dayan.food.mapper.DiscoveryVersionMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;
import java.util.concurrent.TimeUnit;

@Service
public class DiscoveryVersion {

    private static final long LOCAL_TTL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final DiscoveryVersionMapper mapper;
    private final @Nullable TransactionTemplate readTemplate;
    private volatile Snapshot snapshot;

    private record Snapshot(long version, long expiresAtNanos) {}

    public DiscoveryVersion(DiscoveryVersionMapper mapper) {
        this(mapper, null);
    }

    @Autowired
    public DiscoveryVersion(DiscoveryVersionMapper mapper, @Nullable PlatformTransactionManager transactionManager) {
        this.mapper = mapper;
        if (transactionManager == null) {
            this.readTemplate = null;
        } else {
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            template.setReadOnly(true);
            this.readTemplate = template;
        }
    }

    // Lock-free snapshot check runs before acquiring a REQUIRES_NEW DB connection on cache hits.
    public long current() {
        long now = System.nanoTime();
        Snapshot cached = snapshot;
        if (cached != null && now - cached.expiresAtNanos() < 0) {
            return cached.version();
        }
        long latest = readTemplate != null
                ? Objects.requireNonNull(readTemplate.execute(status -> mapper.current()))
                : mapper.current();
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
