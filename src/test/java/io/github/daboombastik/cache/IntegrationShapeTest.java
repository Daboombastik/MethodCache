package io.github.daboombastik.cache;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks that Cache plugs into MethodExecutor's {@code around} with a one-line lambda and no shared types.
 * The stubs below have the same shape as {@code MethodExecutor.AroundFunction} and the retry library's
 * {@code call(Callable)}; this library knows nothing about either.
 */
class IntegrationShapeTest {

    /** Same shape as MethodExecutor.ThrowingFunction. */
    @FunctionalInterface
    interface ThrowingFunction<T, R> {
        R apply(T arg) throws Exception;
    }

    /** Same shape as MethodExecutor.AroundFunction: (inner, arg) -> result. */
    @FunctionalInterface
    interface AroundFunction<T, R> {
        R apply(ThrowingFunction<T, R> inner, T arg) throws Exception;
    }

    @Test
    void cacheFitsIntoAroundAsOneLineLambda() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ThrowingFunction<Long, String> findUser = id -> {
            calls.incrementAndGet();
            return "user-" + id;
        };
        Cache<Long, String> cache = new Cache<>(100);

        AroundFunction<Long, String> layer = (inner, id) -> cache.get(id, inner::apply);

        assertEquals("user-42", layer.apply(findUser, 42L));
        assertEquals("user-42", layer.apply(findUser, 42L));
        assertEquals(1, calls.get());
    }

    @Test
    void cacheOutsideRetry_aHitSkipsRetryEntirely() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ThrowingFunction<String, String> flaky = arg -> {
            if (calls.incrementAndGet() < 3) {
                throw new IOException("connection reset");
            }
            return "ok:" + arg;
        };
        // stand-in for the retry library: retry.call(() -> inner.apply(arg))
        AroundFunction<String, String> retry = (inner, arg) -> {
            for (int attempt = 1; ; attempt++) {
                try {
                    return inner.apply(arg);
                } catch (IOException e) {
                    if (attempt == 3) {
                        throw e;
                    }
                }
            }
        };
        Cache<String, String> cache = new Cache<>(100);

        ThrowingFunction<String, String> retried = arg -> retry.apply(flaky, arg);
        AroundFunction<String, String> cached = (inner, arg) -> cache.get(arg, inner::apply);

        assertEquals("ok:x", cached.apply(retried, "x"));
        assertEquals("ok:x", cached.apply(retried, "x"));
        assertEquals(3, calls.get());   // 2 failures + 1 success; the second call is a cache hit
    }

    @Test
    void cacheWrapsAnySingleMethodInterfaceDirectly() {
        // e.g. an EmbeddingConnector-like interface: float[] embed(String text)
        interface Embedding {
            float[] embed(String text);
        }
        AtomicInteger calls = new AtomicInteger();
        Embedding slow = text -> {
            calls.incrementAndGet();
            return new float[]{text.length()};
        };
        Cache<String, float[]> cache = new Cache<>(1_000);

        Embedding cached = text -> cache.get(text, slow::embed);

        assertSame(cached.embed("hello"), cached.embed("hello"));
        assertEquals(1, calls.get());
    }
}
