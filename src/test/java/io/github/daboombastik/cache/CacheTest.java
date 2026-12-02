package io.github.daboombastik.cache;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CacheTest {

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted();
    }

    // ------------------------------------------------------------ hits and misses

    @Test
    void loaderIsCalledOncePerKey() {
        AtomicInteger calls = new AtomicInteger();
        Cache<String, String> cache = new Cache<>(100);
        Cache.Loader<String, String> upper = s -> {
            calls.incrementAndGet();
            return s.toUpperCase();
        };

        assertEquals("A", cache.get("a", upper));
        assertEquals("A", cache.get("a", upper));
        assertEquals("B", cache.get("b", upper));
        assertEquals("A", cache.get("a", upper));

        assertEquals(2, calls.get());   // one miss for "a", one for "b"
    }

    @Test
    void evictsLeastRecentlyUsedEntryWhenFull() {
        List<String> loaded = new ArrayList<>();
        Cache<String, String> cache = new Cache<>(2);
        Cache.Loader<String, String> upper = s -> {
            loaded.add(s);
            return s.toUpperCase();
        };

        cache.get("a", upper);
        cache.get("b", upper);
        cache.get("a", upper);   // hit: "a" becomes most recently used, "b" is now the eldest
        cache.get("c", upper);   // full: evicts "b"
        cache.get("a", upper);   // still cached
        cache.get("b", upper);   // evicted earlier: loaded again

        assertEquals(List.of("a", "b", "c", "b"), loaded);
    }

    @Test
    void neverGrowsBeyondMaxSize() {
        Cache<Integer, Integer> cache = new Cache<>(10);

        for (int i = 0; i < 1_000; i++) {
            cache.get(i, n -> n * n);
        }

        assertEquals(10, cache.size());
    }

    // ------------------------------------------------------------ time-to-live

    @Test
    void entriesExpireAfterTtl() {
        AtomicLong now = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();
        Cache<String, String> cache = new Cache<>(10, Duration.ofMinutes(5), now::get);
        Cache.Loader<String, String> numbered = s -> s + calls.incrementAndGet();

        assertEquals("a1", cache.get("a", numbered));

        now.addAndGet(Duration.ofMinutes(4).toNanos());
        assertEquals("a1", cache.get("a", numbered));   // still fresh

        now.addAndGet(Duration.ofMinutes(1).toNanos()); // exactly 5 min since it was written
        assertEquals("a2", cache.get("a", numbered));   // expired: loaded again

        assertEquals(2, calls.get());
    }

    @Test
    void readingDoesNotExtendTtl() {
        AtomicLong now = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();
        Cache<String, String> cache = new Cache<>(10, Duration.ofMinutes(5), now::get);
        Cache.Loader<String, String> numbered = s -> s + calls.incrementAndGet();

        cache.get("a", numbered);
        for (int minute = 1; minute <= 4; minute++) {
            now.addAndGet(Duration.ofMinutes(1).toNanos());
            assertEquals("a1", cache.get("a", numbered));
        }
        now.addAndGet(Duration.ofMinutes(1).toNanos());

        assertEquals("a2", cache.get("a", numbered));
    }

    @Test
    void publicTtlConstructorUsesTheRealClock() {
        AtomicInteger calls = new AtomicInteger();
        Cache<String, String> cache = new Cache<>(10, Duration.ofMinutes(5));

        assertEquals("a1", cache.get("a", s -> s + calls.incrementAndGet()));
        assertEquals("a1", cache.get("a", s -> s + calls.incrementAndGet()));
    }

    // ------------------------------------------------------------ what is not cached

    @Test
    void failedLoadIsNotCachedAndItsExceptionIsRethrownUnchanged() {
        AtomicInteger calls = new AtomicInteger();
        IllegalStateException failure = new IllegalStateException("transient");
        Cache<String, String> cache = new Cache<>(100);
        Cache.Loader<String, String> flaky = s -> {
            if (calls.incrementAndGet() == 1) {
                throw failure;
            }
            return "ok";
        };

        assertSame(failure, assertThrows(IllegalStateException.class, () -> cache.get("x", flaky)));
        assertEquals("ok", cache.get("x", flaky));
        assertEquals("ok", cache.get("x", flaky));
        assertEquals(2, calls.get());
    }

    @Test
    void checkedExceptionLeavesGetAsTheSameInstanceWithoutDeclaringIt() {
        IOException failure = new IOException("disk full");
        Cache<String, String> cache = new Cache<>(10);

        try {
            cache.get("x", s -> { throw failure; });   // no throws clause needed here
            fail("expected an exception");
        } catch (Exception e) {
            assertSame(failure, e);
        }
        assertEquals(0, cache.size());
    }

    @Test
    void nullResultIsReturnedButNotCached() {
        AtomicInteger calls = new AtomicInteger();
        Cache<String, String> cache = new Cache<>(100);
        Cache.Loader<String, String> nothing = s -> {
            calls.incrementAndGet();
            return null;
        };

        assertNull(cache.get("x", nothing));
        assertNull(cache.get("x", nothing));
        assertEquals(2, calls.get());
    }

    // ------------------------------------------------------------ invalidate / clear

    @Test
    void invalidateRemovesOneEntry() {
        AtomicInteger calls = new AtomicInteger();
        Cache<String, String> cache = new Cache<>(10);
        Cache.Loader<String, String> numbered = s -> s + calls.incrementAndGet();

        cache.get("a", numbered);
        cache.get("b", numbered);
        cache.invalidate("a");

        assertEquals("a3", cache.get("a", numbered));
        assertEquals("b2", cache.get("b", numbered));
    }

    @Test
    void clearRemovesEverything() {
        Cache<String, String> cache = new Cache<>(10);
        cache.get("a", s -> "A");
        cache.get("b", s -> "B");

        cache.clear();

        assertEquals(0, cache.size());
        assertEquals("A2", cache.get("a", s -> "A2"));
    }

    // ------------------------------------------------------------ concurrency

    /** Waits until {@code thread} is blocked (waiting for another thread's load), or fails after 5 s. */
    private static void awaitBlocked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TIMED_WAITING) {
            if (System.nanoTime() > deadline) {
                fail("thread did not start waiting, state " + thread.getState());
            }
            Thread.sleep(1);
        }
    }

    @Test
    @Timeout(10)
    void concurrentMissesForTheSameKeyLoadOnce() throws Exception {
        Cache<String, String> cache = new Cache<>(10);
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Cache.Loader<String, String> slow = s -> {
            calls.incrementAndGet();
            loading.countDown();
            release.await();
            return "answer";
        };

        AtomicReference<String> first = new AtomicReference<>();
        AtomicReference<String> second = new AtomicReference<>();
        Thread a = new Thread(() -> first.set(cache.get("q", slow)));
        a.start();
        loading.await();                                   // a is inside the loader
        Thread b = new Thread(() -> second.set(cache.get("q", slow)));
        b.start();
        awaitBlocked(b);                                   // b missed too and waits for a's load

        release.countDown();
        a.join();
        b.join();

        assertEquals(1, calls.get());
        assertEquals("answer", first.get());
        assertEquals("answer", second.get());
    }

    @Test
    @Timeout(10)
    void waitingThreadGetsTheSameExceptionAndNothingIsCached() throws Exception {
        Cache<String, String> cache = new Cache<>(10);
        IOException failure = new IOException("model not loaded");
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Cache.Loader<String, String> failing = s -> {
            loading.countDown();
            release.await();
            throw failure;
        };

        AtomicReference<Throwable> seenByA = new AtomicReference<>();
        AtomicReference<Throwable> seenByB = new AtomicReference<>();
        Thread a = new Thread(() -> catching(() -> cache.get("q", failing), seenByA));
        a.start();
        loading.await();
        Thread b = new Thread(() -> catching(() -> cache.get("q", failing), seenByB));
        b.start();
        awaitBlocked(b);

        release.countDown();
        a.join();
        b.join();

        assertSame(failure, seenByA.get());
        assertSame(failure, seenByB.get());
        assertEquals("ok", cache.get("q", s -> "ok"), "the failure was not cached");
    }

    @Test
    @Timeout(10)
    void differentKeysLoadInParallel() throws Exception {
        Cache<String, String> cache = new Cache<>(10);
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        Thread a = new Thread(() -> cache.get("slow", s -> {
            loading.countDown();
            release.await();
            return "slow";
        }));
        a.start();
        loading.await();                                   // "slow" is being loaded...

        assertEquals("fast", cache.get("fast", s -> "fast"));   // ...and "fast" does not wait for it

        release.countDown();
        a.join();
    }

    @Test
    @Timeout(10)
    void interruptedWaiterStopsWaitingWithInterruptedException() throws Exception {
        Cache<String, String> cache = new Cache<>(10);
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread a = new Thread(() -> cache.get("q", s -> {
            loading.countDown();
            release.await();
            return "answer";
        }));
        a.start();
        loading.await();

        AtomicReference<Throwable> seenByB = new AtomicReference<>();
        Thread b = new Thread(() -> catching(() -> cache.get("q", s -> "never called"), seenByB));
        b.start();
        awaitBlocked(b);
        b.interrupt();
        b.join();

        assertInstanceOf(InterruptedException.class, seenByB.get());

        release.countDown();
        a.join();
        assertEquals("answer", cache.get("q", s -> "not called: loaded by a"));
    }

    @Test
    void loaderAskingForItsOwnKeyFailsInsteadOfWaitingForever() {
        Cache<String, String> cache = new Cache<>(10);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> cache.get("a", key -> cache.get("a", k -> "inner")));

        assertTrue(e.getMessage().contains("Recursive load"), e.getMessage());
        assertEquals("ok", cache.get("a", k -> "ok"), "the failed load left nothing behind");
    }

    @Test
    void loaderMayUseOtherKeys() {
        Cache<String, String> cache = new Cache<>(10);

        assertEquals("ab", cache.get("a", key -> key + cache.get("b", k -> k)));
        assertEquals("b", cache.get("b", k -> "not called"));
    }

    private static void catching(Runnable action, AtomicReference<Throwable> seen) {
        try {
            action.run();
        } catch (Throwable t) {
            seen.set(t);
        }
    }

    // ------------------------------------------------------------ settings

    @Test
    void invalidSettingsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new Cache<String, String>(0));
        assertThrows(IllegalArgumentException.class, () -> new Cache<String, String>(10, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new Cache<String, String>(10, Duration.ofSeconds(-1)));
        assertThrows(NullPointerException.class, () -> new Cache<String, String>(10, null));

        Cache<String, String> cache = new Cache<>(10);
        assertThrows(NullPointerException.class, () -> cache.get(null, k -> "x"));
        assertThrows(NullPointerException.class, () -> cache.get("a", null));
        assertThrows(NullPointerException.class, () -> cache.invalidate(null));
    }
}
