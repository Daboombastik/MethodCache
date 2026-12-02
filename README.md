# MethodCache

A tiny, dependency-free, thread-safe LRU cache with optional time-to-live, which loads each missing key
only once at a time.

```java
Cache<String, float[]> embeddings = new Cache<>(1_000);
Cache<String, String>  answers    = new Cache<>(500, Duration.ofHours(1));

String answer = answers.get(prompt, llm::complete);   // complete may throw checked exceptions: no try/catch here
```

Java 21+, no runtime dependencies, JPMS module `io.github.daboombastik.cache`.
The whole library is one class, `Cache<K, V>`, in package `io.github.daboombastik.cache`.

## API

| Member | What it does |
|---|---|
| `new Cache<>(maxSize)` | Holds at most `maxSize` entries; they never expire. |
| `new Cache<>(maxSize, ttl)` | Same, and each entry lives at most `ttl` after it was loaded. |
| `get(key, loader)` | Returns the cached value, or calls `loader`, stores the result and returns it. |
| `invalidate(key)` | Removes one entry. |
| `clear()` | Removes every entry. |
| `size()` | Number of stored entries (expired ones are removed on their next read). |

`loader` is a `Cache.Loader<K, V>`: `V load(K key) throws Exception`. A method reference usually fits:
`embedding::embed`, `repo::findById`, `inner::apply`.

## Rules

- **Size:** when full, the least recently **used** entry (read or written) is evicted.
- **Time-to-live:** counts from when an entry was **written**. Reading it does not extend its life.
- **Not cached:** `null` results and exceptions. The next `get` calls the loader again.
- **Keys:** must not be `null`, and must implement `equals` / `hashCode`.

## One load per key

When several threads miss the same key at the same time, only the first one calls the loader.
The others wait for its result, or get the same exception if it fails. For an expensive call, such as
an LLM answer that takes minutes, two identical concurrent requests cost one call, not two.

Different keys never wait for each other: the loader runs outside the cache's lock.

- Waiting is interruptible: an interrupted waiter stops with `InterruptedException`; the load itself goes on.
- A loader may use other keys of the same cache, but asking for **the key it is loading** would wait for
  itself forever. That is detected and fails with `IllegalStateException`.
- `invalidate` / `clear` remove stored entries. A load already in progress still stores its result when it finishes.

## Checked exceptions

The loader may throw checked exceptions. If it does, nothing is stored and the exception is rethrown as
**the same instance**, without wrapping it and without declaring it. Call sites need no `throws`.
The compiler therefore won't accept `catch (IOException e)` directly around `get`; catch `Exception` and test
its type, or handle checked exceptions inside the loader.

## With MethodExecutor and MethodRetry

The cache knows nothing about [MethodExecutor](https://github.com/Daboombastik/MethodExecutor) or
[MethodRetry](https://github.com/Daboombastik/MethodRetry), and they know nothing about it.
They connect with one-line `around` lambdas:

```java
MethodExecutor<String, String> complete = MethodExecutor.of(llm::complete)
        .around((inner, prompt) -> retry.call(() -> inner.apply(prompt)))   // inner: retries the real call
        .around((inner, prompt) -> answers.get(prompt, inner::apply));      // outer: a hit skips retry entirely
```

Order matters: the layer added last is the outermost one. With the cache outside, a hit returns at once,
and only a miss goes through retry.

Any single-method interface can be wrapped the same way:

```java
EmbeddingConnector cached = text -> embeddings.get(text, embedding::embed);
```

## When to use something else

This cache uses one lock and a `LinkedHashMap`: simple and enough for most applications. For very high
concurrency, statistics, refresh-ahead or size by weight, use [Caffeine](https://github.com/ben-manes/caffeine).

## Build

```bash
mvn verify
```

## License

[Apache License 2.0](LICENSE)
