package io.github.daboombastik.cache;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.LongSupplier;

/**
 * A size-bounded LRU cache with optional time-to-live, loading each missing key at most once at a time.
 *
 * <pre>
 *   Cache&lt;String, float[]&gt; embeddings = new Cache&lt;&gt;(1_000);
 *   Cache&lt;String, String&gt;  answers    = new Cache&lt;&gt;(500, Duration.ofHours(1));
 *
 *   String answer = answers.get(prompt, llm::complete);   // complete may throw checked exceptions
 * </pre>
 *
 * <ul>
 *   <li><b>Size:</b> when full, the least recently <i>used</i> entry (read or written) is evicted.</li>
 *   <li><b>Time-to-live:</b> counts from when an entry was <i>written</i>; reading it does not extend its life.</li>
 *   <li><b>Not cached:</b> {@code null} results and exceptions. The next {@code get} calls the loader again.</li>
 *   <li><b>One load per key:</b> if several threads miss the same key at once, only the first calls the loader;
 *       the others wait for its result, or its exception. Different keys load in parallel: the loader never
 *       runs under the cache's lock.</li>
 * </ul>
 * Thread-safe.
 *
 * @param <K> key type; keys must implement {@code equals}/{@code hashCode} and must not be {@code null}
 * @param <V> value type
 */
public final class Cache<K, V> {

    /** Computes the value for a missing key. May throw checked exceptions; they reach the caller unchanged. */
    @FunctionalInterface
    public interface Loader<K, V> {
        V load(K key) throws Exception;
    }

    private record Slot<V>(V value, long writtenAt) {
    }

    /** A load in progress: the thread doing it, and where waiting threads get its outcome. */
    private record Loading<V>(Thread owner, CompletableFuture<V> outcome) {
    }

    private final long ttlNanos;                    // Long.MAX_VALUE = no expiry
    private final LongSupplier clock;               // System::nanoTime, replaceable in tests
    private final LinkedHashMap<K, Slot<V>> entries;
    private final Map<K, Loading<V>> loading = new HashMap<>();
    private final Object lock = new Object();

    /** A cache holding at most {@code maxSize} entries, which never expire. */
    public Cache(int maxSize) {
        this(maxSize, null, System::nanoTime);
    }

    /** A cache holding at most {@code maxSize} entries, each for at most {@code ttl} after it was loaded. */
    public Cache(int maxSize, Duration ttl) {
        this(maxSize, Objects.requireNonNull(ttl, "ttl"), System::nanoTime);
    }

    Cache(int maxSize, Duration ttl, LongSupplier clock) {
        if (maxSize < 1) {
            throw new IllegalArgumentException("maxSize must be >= 1, was " + maxSize);
        }
        if (ttl != null && (ttl.isNegative() || ttl.isZero())) {
            throw new IllegalArgumentException("ttl must be positive, was " + ttl);
        }
        this.ttlNanos = ttl == null ? Long.MAX_VALUE : ttl.toNanos();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {   // true = access order (LRU)
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<K, Slot<V>> eldest) {
                return size() > maxSize;
            }
        };
    }

    /**
     * Returns the cached value for {@code key}, or loads, stores and returns it.
     * <p>
     * If the loader throws, nothing is stored and the exception is rethrown as <b>the same instance</b>, without
     * wrapping and without being declared, so checked exceptions need no {@code throws} at the call site.
     * Threads that were waiting for this load get the same exception.
     * <p>
     * A loader must not ask the cache for the key it is loading: that is detected and fails with
     * {@link IllegalStateException}, rather than waiting forever for itself.
     */
    public V get(K key, Loader<? super K, ? extends V> loader) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(loader, "loader");

        Loading<V> inProgress;
        Loading<V> mine = null;
        synchronized (lock) {
            V cached = fresh(key);
            if (cached != null) {
                return cached;
            }
            inProgress = loading.get(key);
            if (inProgress == null) {
                mine = new Loading<>(Thread.currentThread(), new CompletableFuture<>());
                loading.put(key, mine);
            }
        }

        if (inProgress != null) {
            if (inProgress.owner() == Thread.currentThread()) {
                throw new IllegalStateException("Recursive load: the loader for key " + key + " asked for the same key");
            }
            return await(inProgress);
        }
        return load(key, loader, mine);
    }

    /** Removes the entry for {@code key}. A load already in progress for it still stores its result. */
    public void invalidate(K key) {
        Objects.requireNonNull(key, "key");
        synchronized (lock) {
            entries.remove(key);
        }
    }

    /** Removes every entry. Loads already in progress still store their results. */
    public void clear() {
        synchronized (lock) {
            entries.clear();
        }
    }

    /** Number of stored entries, including expired ones not cleaned up yet (they go on their next read). */
    public int size() {
        synchronized (lock) {
            return entries.size();
        }
    }

    // ---------------------------------------------------------------- internals

    /** The stored value, or null on a miss; an expired entry is removed. Call under the lock. */
    private V fresh(K key) {
        Slot<V> slot = entries.get(key);
        if (slot == null) {
            return null;
        }
        if (clock.getAsLong() - slot.writtenAt() >= ttlNanos) {   // overflow-safe comparison
            entries.remove(key);
            return null;
        }
        return slot.value();
    }

    /** This thread does the load, outside the lock, then publishes the outcome to waiting threads. */
    private V load(K key, Loader<? super K, ? extends V> loader, Loading<V> mine) {
        V value;
        try {
            value = loader.load(key);
        } catch (Throwable failure) {   // Throwable: waiters must be released on an Error too
            synchronized (lock) {
                loading.remove(key);
            }
            mine.outcome().completeExceptionally(failure);
            throw sneakyThrow(failure);
        }
        synchronized (lock) {
            loading.remove(key);
            if (value != null) {
                entries.put(key, new Slot<>(value, clock.getAsLong()));
            }
        }
        mine.outcome().complete(value);
        return value;
    }

    /** Waits for another thread's load. Interruptible: an interrupt ends the wait with InterruptedException. */
    private V await(Loading<V> other) {
        try {
            return other.outcome().get();
        } catch (ExecutionException e) {
            throw sneakyThrow(e.getCause());
        } catch (InterruptedException e) {
            throw sneakyThrow(e);
        }
    }

    /** Rethrows {@code e} unchanged; the generic cast is erased, so checked exceptions pass undeclared. */
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException sneakyThrow(Throwable e) throws E {
        throw (E) e;
    }
}
