package com.dayan.food.cache;

import com.dayan.food.mapper.DiscoveryVersionMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DiscoveryCacheTests {

    @Test
    void lateReadCannotPopulateNewVersionWithOldValue() {
        var versions = mock(DiscoveryVersion.class);
        var epoch = new java.util.concurrent.atomic.AtomicLong(1);
        when(versions.current()).thenAnswer(call -> epoch.get());
        var cache = new DiscoveryCache(versions, true);
        var calls = new AtomicInteger();
        String value = cache.get("catalog", true, () -> {
            if (calls.incrementAndGet() == 1) {
                epoch.incrementAndGet();
                return "old";
            }
            return "new";
        });
        assertEquals("new", value);
        assertEquals(2, calls.get());
        assertEquals("new", cache.get("catalog", true, () -> {
            fail("must hit new version");
            return "invalid";
        }));
    }

    @Test
    void disabledCacheNeverReturnsSavedContentOrOpensVersionTransactions() {
        var versions = mock(DiscoveryVersion.class);
        var cache = new DiscoveryCache(versions, false);
        assertEquals("first", cache.get("same", true, () -> "first"));
        assertEquals("second", cache.get("same", true, () -> "second"));
        verifyNoInteractions(versions);
    }

    @Test
    void evictionFailureDoesNotTurnCommittedWriteIntoFailure() {
        var cache = mock(org.springframework.cache.Cache.class);
        doThrow(new IllegalStateException("offline")).when(cache).clear();
        assertDoesNotThrow(() -> new CacheInvalidator().clear(cache));
    }

    @Test
    void versionSnapshotReusesShortReadAndInvalidatesExplicitly() {
        var mapper = mock(DiscoveryVersionMapper.class);
        when(mapper.current()).thenReturn(1L, 2L);
        var version = new DiscoveryVersion(mapper);
        assertEquals(1L, version.current());
        assertEquals(1L, version.current());
        verify(mapper, times(1)).current();

        version.invalidateLocal();
        assertEquals(2L, version.current());
        verify(mapper, times(2)).current();
    }

    @Test
    void springAopProxySnapshotHitsOpenZeroJdbcConnections() throws Exception {
        try (var context = new AnnotationConfigApplicationContext(AopProxyTestConfig.class)) {
            DiscoveryVersion proxied = context.getBean(DiscoveryVersion.class);
            DataSource dataSource = context.getBean(DataSource.class);
            DiscoveryVersionMapper mapper = context.getBean(DiscoveryVersionMapper.class);

            for (int i = 0; i < 10; i++) {
                assertEquals(5L, proxied.current());
            }
            verify(dataSource, times(1)).getConnection();
            verify(mapper, times(1)).current();

            proxied.invalidateLocal();
            assertEquals(6L, proxied.current());
            verify(dataSource, times(2)).getConnection();
            verify(mapper, times(2)).current();
        }
    }

    @Configuration
    @EnableTransactionManagement
    static class AopProxyTestConfig {
        @Bean
        DataSource dataSource() throws Exception {
            DataSource ds = mock(DataSource.class);
            Connection conn = mock(Connection.class);
            when(conn.getAutoCommit()).thenReturn(true);
            when(conn.isReadOnly()).thenReturn(false);
            when(ds.getConnection()).thenReturn(conn);
            return ds;
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource ds) {
            return new DataSourceTransactionManager(ds);
        }

        @Bean
        DiscoveryVersionMapper discoveryVersionMapper() {
            DiscoveryVersionMapper mapper = mock(DiscoveryVersionMapper.class);
            when(mapper.current()).thenReturn(5L, 6L);
            return mapper;
        }

        @Bean
        DiscoveryVersion discoveryVersion(DiscoveryVersionMapper mapper, PlatformTransactionManager txManager) {
            return new DiscoveryVersion(mapper, txManager);
        }
    }
}
