# Choose by result shape

Paths below are relative to the library source for the resolved version. The examples use Java 8 syntax and assume the named executors, inputs and business functions already exist.

## Reuse the application runtime <a id="setup"></a>

Look for an existing `ParRuntime` or injected `Par` before adding one. Register a physical executor once at application startup. A default binding is needed for `defaultPar()`. Use a named binding when the application isolates downstream resources.

```java
ParId io = ParId.of("io");
ParRuntime runtime = ParRuntime.builder().register(io, pool).defaultPar(io).build();
Par ioPar = runtime.defaultPar();
```

The application owns `pool`. Do not close an injected pool or runtime at the end of a request. Follow [shutdown and cleanup](pitfalls.md#lifetime). For Maven coordinates and a runnable program see the release's `README.md`. For registration and rejection behavior see `docs/en/reference/diagnostics.md#executor-registration` (0.6.0 uses `docs/en/reference/executor-registration.md`).

## Map a collection <a id="batch"></a>

Use a batch for one operation per element. Choose a positive top-level timeout and size the window against the downstream budget. This 0.7.0 development example assumes an existing `Par` and an unchecked lookup function.

```java
TaskBatchResult<Account> result = ioPar.batch("accounts", Duration.ofSeconds(3))
        .parallelism(8)
        .map(ids, this::lookup)
        .runAll();
List<Account> accounts = result.valuesOrThrow();
```

Build and execute each draft once on the same thread. The terminal call snapshots the inputs, inherits context, starts timing, submits work and blocks the caller. Reuse immutable options with `ioPar.batch(options)`.

For a reduction under the same deadline, insert `.combine(combinePar, this::summarize)` before `.runAll()`. The reduction runs only if all elements succeed. Read the summary through `terminalValueOrThrow()` on the returned `BatchCombinedResult`.

The window bounds running plus queued submissions for this batch. Ten concurrent requests can each open their own window. Keep a separate service-wide capacity limit if needed. Values follow input order.

On 0.6.0 use `ioPar.map(ids, this::lookup, options)` or `ioPar.mapAndCombine(ids, this::lookup, options, combinePar, this::summarize)` directly.

Read `docs/en/user-guide.md#submission-window` and `#batch-combine`. See `demo/src/test/java/demo/article/G6_BatchDbQueryTest.java` for database shards.

## Bind typed request inputs <a id="scope-inputs"></a>

Check that the resolved 0.7.0 snapshot exposes `ScopeLocal` and the methods you plan to call. Share the key object with readers. Two keys with the same label are independent.

```java
static final ScopeLocal<String> TRACE = ScopeLocal.named("trace");
static final ScopeLocal<String> TENANT = ScopeLocal.named("tenant");
static final TaskOptions AUDIT = TaskOptions.inheritTimeout().inheritOnly(TRACE);
```

Use `binding(TRACE, id)` on the group or batch before declaring work. Read `TRACE.get()` for a required trace or `TRACE.find().orElse("-")` for a missing trace. A member using `AUDIT` inherits only the group's trace. The combine starts from the group independently. Batch elements and their combine share one set of inputs.

Choose one source on a start, `BatchOptions` or `TaskOptions`. The last choice wins. Use `inheritAll()` (default), `inheritNone()`, `inheritOnly(TRACE)`, `inheritExcept(TENANT)` (includes future keys) or `baseContext(saved)`. None clears explicit bindings. To keep the registering task's trace in a callback, save `ScopeContext.capture().select(TRACE)` there and read the snapshot explicitly.

Bindings normally survive through task cleanup. A group or batch can opt into `revokeBindingsOnClose()` to block subsequent reads of its own bindings after bounded cleanup. Both `get()` and `find()` then throw `IllegalStateException`, even for descendants that inherited them. Earlier snapshots retain their values. Scope inputs do not control TTL or rebind an adopted producer. See `docs/en/user-guide.md#scope-inputs`.

## Keep individual outcomes <a id="outcomes"></a>

Default fail-fast cancels unfinished siblings on mapper failure. If independent items must continue, set `.joinPolicy(JoinPolicy.AWAIT_ALL)` before `.map(...)` (on `BatchOptions` for 0.6.0) and inspect `results()` in input order.

If `execute()` throws before a mapper starts, submission stops under either policy. That input and later inputs report `SUBMISSION_REJECTED` unless cancellation won first for that input. A saturated pool using `CallerRunsPolicy` can run a mapper inline and return normally. Examine each result's `termination()`. A null successful return, failure and cancellation are distinct. Don't catch all failures and return null. Handle checked exceptions at the application boundary and preserve their causes.

Use `valuesOrThrow()` for an all-success value contract. For metrics read `terminationKindCounts()` even when execution snapshots are missing.
See `docs/en/user-guide.md#join-policy`, `#task-future-attribution` and `docs/en/user-guide.md#nullability` (0.6.0 uses `docs/en/reference/nullability-annotations.md`).

## Accept interchangeable replies <a id="race"></a>

Choose `raceK` for equivalent candidates such as read replicas. A race for one success differs from accepting the first completion, which might fail. On the 0.7.0 development line, `raceK(k)` executes the mapped batch.

```java
BatchRaceResult<Reply> replies = ioPar.batch("replicas", Duration.ofMillis(300))
        .map(replicas, this::read)
        .raceK(2);
List<Reply> accepted = replies.winnerValuesOrThrow();
```

On 0.6.0 use `ioPar.raceK(2, replicas, this::read, options)` directly.

Winners follow acceptance order. Validate k against the number of inputs. A race decides when k successes arrive or become impossible, unless cancellation wins first. Do not add `AWAIT_ALL`. A losing request may still execute. Avoid duplicate writes unless the business operation makes them safe. Two successes alone do not establish agreement between their values.

Read `docs/en/user-guide.md#race-k`.

## Combine named operations <a id="group"></a>

Use a fresh group for distinct operations such as profile and stock. Bind a typed `TaskKey` for each member, choose the appropriate `Par` per resource and keep the keys for result reads. Register the work before calling `runAll()` once.

Check the combine's admission path. The example reuses `ioPar` and assumes queue space or another available worker. A single-worker handoff pool can reject the combine while the last lookup still occupies its worker. For that configuration select a separate registered executor with capacity.

```java
TaskKey<User> user = TaskKey.named("user");
TaskKey<Stock> stock = TaskKey.named("stock");
TaskKey<Page> page = TaskKey.named("page");
TaskGroupResult<Page> result = runtime.group("page", Duration.ofSeconds(2))
        .par(user, dbPar, this::loadUser)
        .par(stock, ioPar, this::loadStock)
        .combineValues(page, ioPar, values -> render(values.valueOf(user), values.valueOf(stock)))
        .runAll();
Page view = result.terminalValueOrThrow();
```

Use a value combine only when every required value must be present. For partial rendering examine the version's result-aware APIs and define a fallback per member. Avoid blocking a pool worker on work that needs the same saturated pool.

Read `docs/en/user-guide.md#task-group`. For a call already in flight, read [ownership](pitfalls.md#ownership).
