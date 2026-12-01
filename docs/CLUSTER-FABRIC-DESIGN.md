# Elements Cluster Fabric — Current State & Completion Plan

**Status:** WIP documentation and completion plan, drafted from branch `feature/issue-10-cluster-fabric` (HEAD `4d6af8d07`, 2026-11-30). **All five open questions resolved 2026-11-30** (answers recorded as note replies on this document): endpoint path is `/cluster/v1`; `SchedulerContext` is deleted, not ported; the persistent-multiplexed connection model is confirmed; auth rides the OIDC-era minted-session machinery; `@ElementEventConsumer` scanning verified empirically.
**Execution status 2026-12-01:** Phases 0 and 1 **complete and pushed** (branch head `a0106a116` — merge of main + transport fixes + full-reactor build restoration; 46,682 tests green locally, Docker-Mongo modules CI-validated, "Branch Build" in progress at push time). Next: **Phase 2** — registry, connection lifecycle, metadata push (incl. capacity-state flagging), and the restored cluster health check.

**Scope:** This document records what the cluster-fabric branch actually contains today — the module reorg, the WebSocket transport, the wire protocol, the dispatch pipeline — verified by building the new modules and running their tests. It then lists the known defects in the WIP code and the remaining work, phased, to finalize the feature tracked by [elements#10](https://github.com/NamazuStudios/elements/issues/10).

**Diagrams:** ASCII throughout, so they render in the notebook, the repo, and terminals. The deep-dive companion page **"Cluster Fabric — Detailed Design"** holds the full second pass: architecture, wire spec, message-flow diagrams, connection-lifecycle state machine, wiring, auth, and test strategy.

## Background

The cluster RPC fabric (the original `rt-*` modules, built on JeroMQ) was intentionally disabled for the Elements 3.0 release: not broken, but unmaintained, and the business case did not justify the upkeep. Upcoming requirements need it back. Four planning documents (`CLUSTER-RPC-PLAN.md`, `RT-TRANSPORT-COMPARISON.MD`, `CLUSTER-CAPACITY.md`, `APP_NODE_IMPLEMENTATION_PLAN.md`, preserved as issue #10 comments) worked through renovating JeroMQ vs. replacing it, and converged on replacement with a Jakarta WebSocket transport.

Why WebSocket wins, in how this codebase actually used ZMQ: the JeroMQ usage was DEALER/ROUTER as a glorified TCP socket with length-prefixed framing and routing-identity envelopes — no PUB/SUB, no multi-peer fanout, no `inproc://`. WebSocket is a strict superset of that plus a free HTTP layer: auth via the existing session-secret pipeline, TLS via the existing Jetty SSL config, standard close codes, L7 proxy compatibility, ping/pong liveness, and observability that already works for the REST API. JeroMQ's threading model fights Java's concurrency primitives, and the codebase is pinned to an old JeroMQ because upstream 0.6.0 hangs under this usage pattern.

### Naming evolution

The branch carries the design's third name. The original plan called the new modules `cluster-ws` / `cluster-ws-guice`; the second-stage plan (issue #10 comment, 2026-08) renamed them `cluster-fabric` / `cluster-fabric-guice`; the current branch settles on:

- `cluster-common` — wire DTOs and the binary codec (shared by client and server)
- `cluster-common-kryo` — Kryo serialization backend (the old `rt-kryo`, rehomed)
- `cluster-client` — everything a cluster *participant* needs to dial peers: the WS invoker, proxy builder, invocation handler builder, SRV discovery
- `cluster-server` — the WS endpoint and the invocation dispatcher (what serves incoming RPCs)

## What the branch has done

### Module topology (verified)

Deleted outright (21 modules): `app-node`, `setup`, `rpc-api`, `rpc-api-guice`, `rpc-api-jetty`, `rt-common`, `rt-server`, `rt-server-cluster` (and `-guice`, `-node`), `rt-fst`, `rt-fst-guice`, `rt-jackson`, `rt-jackson-guice`, `rt-kryo-guice`, `rt-jersey`, `rt-jersey-guice`, `rt-kryo` (rehomed), plus assorted `-guice` pairs absorbed elsewhere.

Renamed / rehomed off the `rt.*` namespace:

| Old | New |
|---|---|
| `rt-kryo` | `cluster-common-kryo` (`dev.getelements.elements.cluster.common.kryo`) |
| `rt-jersey`, `rt-jersey-guice` | `common-jersey`, `common-jersey-guice` |
| `rt-jackson`-style deps | absorbed into `common-*` |
| `guice` | `common-guice` |
| `rt-server-transact*` | `sdk-cluster-transact*` |
| `rt.common.util.Hex`-style shims | empty `@Deprecated` subclasses pointing at new homes |

New modules (all four compile cleanly on JDK 21; `mvn -pl cluster-common,cluster-common-kryo,cluster-client,cluster-server -am install` succeeds):

```
┌──────────────────────────────────────────────────────────────────────┐
│                               jetty-ws                               │
│      ElementsMain --mode external|worker   ·   --web-service …       │
└──────────┬───────────────────────────────────────────────┬───────────┘
           │ worker mode only: register endpoint           │ both modes: client block
           ▼                                               ▼
┌───────────────────────┐                    ┌────────────────────────────┐
│   deployment-jetty    │                    │    ElementsCoreModule      │
│  /cluster/v1 endpoint │                    │  cluster-client bindings   │
└──────────┬────────────┘                    └─────────────┬──────────────┘
           │ serves RPCs                                   │ issues RPCs
           ▼                                               ▼
┌───────────────────────┐    Envelope frames (binary) ┌────────────────────┐
│    cluster-server     │◀══════ persistent, ════════▶│   cluster-client   │
│ · InvocationEndpoint  │     multiplexed WSS         │ · RemoteInvoker    │
│ · StandardRemote...   │                             │ · ProxyBuilder /   │
│   Dispatcher          │                             │   HandlerBuilder   │
│ · (new) MetadataSvc   │                             │ · InvokerRegistry  │
└──────────┬────────────┘                             └─────────┬──────────┘
           │ resolves through                                   │ addresses by
           ▼                                                    ▼
┌──────────────────────────────────────────────────────────────────────────┐
│                            sdk-cluster  (public SDK)                     │
│ RemoteInvocationDispatcher · RemoteInvoker · RemoteInvokerRegistry        │
│ RemoteElementRegistry · RemoteElementAddress · IDs · routing strategies   │
└──────────────────────────────────────────────────────────────────────────┘
           ▲                                        ▲
           │ PayloadReader/Writer SPI               │ PayloadReader/Writer SPI
┌──────────┴───────────┐              ┌─────────────┴───────────────┐
│   cluster-common     │              │    cluster-common-kryo      │
│ Envelope sealed i/f  │              │ KryoInstance (thread-local) │
│ Encoder / Decoder    │              │ KryoPayloadReader/Writer    │
│ (magic frame)        │              │ Throwable + UUID serializers│
└──────────────────────┘              └─────────────────────────────┘
```

- `cluster-common` — Kotlin. `Envelope` sealed interface + four payload records, `BinaryPayloadWriterEncoder` / `BinaryPayloadReaderDecoder` (Jakarta WS binary encoder/decoder pair with magic-header framing), `Constants`.
- `cluster-common-kryo` — Java. `KryoInstance` (registration-not-required, UUID + Throwable serializers), `KryoPayloadReader`/`KryoPayloadWriter` implementing the SDK's `PayloadReader`/`PayloadWriter` SPI.
- `cluster-client` — mixed. `JakartaWebsocketRemoteInvoker` (`@ClientEndpoint`, Kotlin), `JakartaWebsocketRemoteInvocation` / `JakartaWebsocketAsyncOperation` (per-call state machines, Kotlin), `StandardProxyBuilder` / `StandardRemoteInvocationHandlerBuilder` (Java, dynamic-proxy machinery), `JndiSrvInstanceDiscoveryService` + `JndiInstanceHostInfo` (DNS SRV discovery, migrated from the deleted `rt-*` tree), `SharedMethodHandleCache`.
- `cluster-server` — mixed. `JakartaWebsocketInvocationEndpoint` (`@ServerEndpoint("/remote")`, Kotlin), `StandardRemoteInvocationDispatcher` (Kotlin, the element-based dispatch engine), plus a 10-case TestNG suite (`StandardRemoteInvocationDispatcherTest`, all passing).

### The wire protocol

Every frame is a binary WebSocket message shaped as: `magic:int (0x00010000)`, `envelopeType:int (ordinal)`, `payload` (Kryo-serialized). The `Envelope` sealed interface discriminates five types:

```
 byte 0                3 4                7 8               …
┌──────────────────────┬──────────────────┬───────────────────────────┐
│  magic   = 0x00010000│  type = ordinal  │  payload (Kryo-serialized)│
│  (int32, big-endian) │  (int32)         │  of the concrete Envelope │
└──────────────────────┴──────────────────┴───────────────────────────┘
        ▲                      ▲                        ▲
        │ compatibility gate   │ discriminator,         │ Kryo resolves the
        │ (mismatch → reject   │ append-only registry   │ concrete class from
        │  frame immediately)  │                        │ the payload stream
```

| Type | Payload | Direction |
|---|---|---|
| `INVOCATION` | `InvocationEnvelope(id, Invocation)` | client → server |
| `INVOCATION_RESULT` | `InvocationResultEnvelope(id, mode SYNC\|ASYNC, param, InvocationResult)` | server → client |
| `INVOCATION_ERROR` | `InvocationErrorEnvelope(id, InvocationError)` | server → client |
| `INSTANCE_METADATA` | `InstanceMetadataEnvelope(InstanceMetadata)` | server → client |
| `NULL` | — | reserved |

The `id` field correlates responses to requests, which is what makes the **persistent-connection, multiplexed** model work: the current WIP holds one WebSocket session open per peer and multiplexes all in-flight invocations over it, keyed by UUID. (This supersedes both the original JeroMQ two-tier design and the "one connection per invocation" model from the second-stage plan — the envelope `id` exists precisely because of this.)

The `Invocation` DTO routes by address: `RemoteElementMethodAddress` = `RemoteInstanceSelector` (instanceId?, deploymentId?) → element name[index] → service type[#name] → method name + parameter type names. Server-side dispatch resolves that address through the loaded `ElementRuntimeService.RuntimeRecord` map.

### The dispatch pipeline (server, working)

`StandardRemoteInvocationDispatcher`:

1. Accepts `Invocation` + `ResultAsyncHandler`; hands work to a virtual-thread-per-task executor (dispatch can block arbitrarily long, e.g. `Dispatch.Type.FUTURE`'s `Future.get`).
2. Resolves `DeploymentId` from the invocation address → `RuntimeRecord` (populated via `@ElementEventConsumer(ElementRuntimeService.RUNTIME_LOADED/UNLOADED)` methods).
3. Finds the named `Element` in the deployment, resolves the service class **through the element's own classloader** (`Class.forName(type, false, classLoader)`) — this preserves element classloader isolation.
4. Looks the service instance up via `ElementServiceKey` in the element's `ServiceLocator`.
5. Rebuilds arguments: `@Serialize` params consume wire arguments; `@ResultHandler` / `@ErrorHandler` params get synthesized `java.lang.reflect.Proxy` instances that push results/errors back over the wire with the correct parameter index (raw parameter position, not handler ordinal — regression-tested).
6. Reflects the method, invokes, and interprets by `Dispatch.Type`: `SYNCHRONOUS` returns directly; `FUTURE` blocks on the returned `Future` (unwrapping `ExecutionException`); `ASYNCHRONOUS`/`SUBSCRIPTION` results flow through the synthesized handler proxies.
7. All failure paths — unknown deployment/element/service/method, bad parameter types, target exceptions — surface as `InvocationErrorEnvelope` carrying the reconstructed `Throwable` (Kryo `ThrowableSerializer` preserves exception types across the wire).

End-to-end shape of a synchronous call (full sequence diagrams — sync, async-handler, and FUTURE — are in the Detailed Design page):

```
 Caller     HandlerBuilder    RemoteInvoker      WS           Endpoint      Dispatcher     Element svc
   │ echo("hi") │                 │                │              │             │              │
   │───────────▶│ address+args    │                │              │             │              │
   │            │────────────────▶│ mint id, send  │              │             │              │
   │            │                 │───────────────▶│─────────────▶│ decode ────▶│ vthread exec │
   │            │                 │                │              │             │─────────────▶│ invoke
   │            │                 │                │◀─────────────│◀────────────│ result env.  │◀─ return
   │◀─ "hi" ────│◀─ future done ──│◀─ demux by id ─│              │             │              │
```

Test coverage (all passing, ~1.2s): sync dispatch, method exception unwrapping, missing deployment/element/service errors, async result + async error delivery, multiple result handlers with raw parameter indices, FUTURE resolution, runtime unload removal.

### The invocation pipeline (client, WIP)

`JakartaWebsocketRemoteInvoker` implements the SDK's `InstanceRemoteInvoker`: `invokeAsync` / `invokeCompletionStage` register a per-call state object (`RemoteInvocationState`) in a `TreeMap<String, RemoteInvocationState>` keyed by UUID, then send the `InvocationEnvelope`. Incoming frames are demultiplexed by `id` back to the state object. `invokeSync`/`invokeFuture`/`invokeAsyncV` come free as default methods on the `RemoteInvoker` interface layered on `invokeCompletionStage`. The invoker also tracks `InstanceMetadata` updates (the `INSTANCE_METADATA` envelope type) and publishes close events — the hooks the (not yet written) registry needs to prune dead peers.

`StandardRemoteInvocationHandlerBuilder` turns a `@RemotelyInvokable`-annotated interface method into an `InvocationHandler`: resolves the `Dispatch.Type`, assembles the `RemoteElementMethodAddress` (with per-call `@Addressing` overrides), serializes `@Serialize` parameters, wires result/error consumers for handler-style methods, and coerces return values (`Future` passthrough, `CompletionStage` await, plain sync return). `StandardProxyBuilder` caches handlers per method with an optional `MethodHandle` cache and supports default-method passthrough.

`JndiSrvInstanceDiscoveryService` polls DNS SRV records on a configurable interval and publishes discovery/undiscovery events — the discovery feed the (not yet written) connection layer will consume. The client-side per-call state machine (post-fix design; deferred-based, no busy-wait) is specified in the Detailed Design page's "Client invocation internals".

### ID model changes

- `DeploymentId` is the new first-class deployment identity; `ApplicationId` remains as an empty `@Deprecated` subclass for semver safety, with `equals()` relaxed to `instanceof` so mixed-type map lookups keep working.
- `NodeId` still exists but addressing now flows primarily through `RemoteInstanceSelector` (instanceId + deploymentId, each nullable/wildcard).
- `DeploymentId.forUniqueName(String)` deterministically hashes a deployment's unique name — server-side dispatch keys the runtime map by this, and clients must build selectors the same way.

## Known defects in the WIP code

Found by reading the new modules line-by-line; none are speculative:

1. **FIXED (Phase 0).** `BinaryPayloadReaderDecoder.decode` re-reads the magic header as the ordinal. After `bytes.getInt()` consumes the magic, the code calls `bytes.getInt(0)` — an *absolute* read at index 0, i.e. the magic again — so the "ordinal" is always `0x00010000` (65536), and `Envelope.Type.entries[65536]` throws `IndexOutOfBoundsException`. Every decoded frame fails. Fix: relative `bytes.getInt()`. (Unit-test gap: the codec pair has no round-trip test.)

2. **FIXED (Phase 0, via programmatic Endpoint).** Kotlin `suspend` on Jakarta WS lifecycle callbacks breaks the client endpoint. `JakartaWebsocketRemoteInvoker` declares `@OnOpen suspend fun onOpen(...)`, likewise `@OnMessage`/`@OnError`/`@OnClose`. A `suspend` function compiles with an extra `Continuation` parameter and an `Object` return, so the WebSocket container cannot map these methods to the annotation contract — the endpoint deploys but never receives events. The callbacks must be plain functions that hand off to a coroutine scope internally.

3. **FIXED (Phase 0, future-based signaling).** Busy-wait deadlock in the per-call state machines. Both `JakartaWebsocketRemoteInvocation.send()` and `JakartaWebsocketAsyncOperation.send()` spin `while (...) yield()` **while holding the kotlinx `Mutex`** (`mutex.withLock` holds ownership across suspension). The completion callbacks (`onInvocationResult` etc.) need that same mutex to update state, and can never acquire it while the sender spins → every invocation deadlocks. Replace with proper signaling: per-expectation `CompletableDeferred`s, or a `Channel`/`select` loop; no shared lock across the wait.

4. **FIXED (Phase 0).** Client endpoint declares no encoders/decoders. `@ClientEndpoint` is bare, so `sendObject(Envelope)` has no `Encoder.Binary<Envelope>` and incoming binary frames have no `Decoder` — the session can't speak the wire protocol even after fixes 1–3. Needs `@ClientEndpoint(encoders = [BinaryPayloadWriterEncoder::class], decoders = [BinaryPayloadReaderDecoder::class], configurator = ...)`. The `PayloadReader`/`PayloadWriter` must ride `userProperties` via a `ClientEndpointConfig.Configurator` (the decoder throws `IllegalStateException` in `init` without them).

5. **FIXED (Phase 0).** Server endpoint has the same registration gaps. `@ServerEndpoint("/remote")` declares no encoders/decoders, and `onOpen` fetches the dispatcher from `config.userProperties[INVOCATION_DISPATCHER]` — but a plain `@ServerEndpoint` gives the container-generated config empty user properties, so the cast yields null. A `ServerEndpointConfig` with a `Configurator` (or programmatic endpoint registration at bootstrap, per the original plan's `deployment-jetty` wiring) is required to inject the dispatcher and codec dependencies. The path also still reads `/remote` rather than the planned `/cluster/v1`.

6. **FIXED (Phase 0, `connect()`).** The invoker never dials. `session` is only set from `@OnOpen`; no code constructs the endpoint or calls `ContainerProvider.getWebSocketContainer().connectToServer(...)`. There is no reconnect/backoff, no dial-on-demand, and no graceful close. The whole "connection lifecycle" layer — who turns an `InstanceHostInfo` from discovery into a dialed, ready `JakartaWebsocketRemoteInvoker`, and who tears it down — does not exist yet.

7. **FIXED (Phase 0).** `operations` map leaks and races. `TreeMap` mutated from WS threads without synchronization; entries are never removed after completion (success or error), so the map grows without bound per session.

8. **No server → client metadata publication.** The client handles `INSTANCE_METADATA` envelopes, but nothing on the server ever sends them (no `ElementMetadataService` implementation serving `InstanceMetadata` over the fabric).

9. **The dispatcher is an unowned island.** `StandardRemoteInvocationDispatcher` relies on `@ElementEventConsumer` methods to learn about runtime loads/unloads, but nothing instantiates it, subscribes it to `ElementRuntimeService` events, or binds it in Guice. (The tests call the event methods directly.) **Verified empirically 2026-11-30:** `DefaultElementLoaderFactory.extractConsumedEvents()` scans `@ElementEventConsumer` only during element load, and only accepts methods whose declaring class is an exported service of that Element (`@ElementServiceExport`) or which route `via=@ElementServiceReference(...)` to one — anything else fails element load with `SdkException`. The dispatcher is a plain Guice singleton, not an element service, so its annotations are dead as the WIP stands. Remedies: expose the dispatcher as an exported service of the server's shared-classpath element, or subscribe it explicitly at bootstrap (Phase 2 does the latter as the robust default).

10. **FIXED (Phase 0).** Silent `@OnError` on the server endpoint — swallows every failure with no logging. At minimum log at ERROR with session context.

## What is missing entirely (the integration frontier)

Verified by searching the whole tree: **no production code references the new `cluster.*` packages yet.** The four new modules are islands. Specifically:

1. **~~Dependent tier does not compile.~~ RESOLVED (Phase 1, 2026-12-01, commit `cbb2c016d`).** All 13 modules re-pointed off the deleted `dev.getelements.elements.rt.*` namespace; the full reactor compiles and 46,682 tests pass locally. Remaining `rt.*` occurrences are config-key *strings* only (Phase 4's rename with its migration table).

2. **No `RemoteInvokerRegistry` implementation.** The interface (`getAllInstanceMetadata`, `getBestRemoteInvoker(selector)`, `getAllRemoteInvokers(selector)`) survives in `sdk-cluster`, and the routing strategies (`DefaultRoutingStrategy`, `BroadcastRoutingStrategy`, aggregates) still consume it — but every implementation was deleted with `rt-server-cluster`.

3. **No `RemoteElementRegistry` implementation.** Interface only.

4. **No Guice modules** for cluster-client / cluster-server (the old `{component}` + `{component}-guice` pairing is missing for the new modules), and no bootstrap registration of the server endpoint in `deployment-jetty` / `jetty-ws`.

5. **No auth.** The plan (issue #10 phase 5) calls for the WS upgrade handshake to carry the existing session-secret, validated through `SessionDao`/`SessionService` against shared MongoDB. Nothing validates anything today.

6. **No capacity model.** The `InstanceMetadata.quality` random-double placeholder is still the load signal; the `CLUSTER-CAPACITY.md` redesign (available/total resource accounting) remains future work, transport-independent.

7. **Docs.** `HACKING.md`'s module synopsis still describes the pre-reorg topology; the wire-protocol doc (planned for issue #10 phase 9) doesn't exist.

## Completion plan

Phased so each lands green: every phase ends with the full build passing. Estimated effort is per-phase, assuming one developer.

```
Phase 0 ──┐
          ├─────────▶ Phase 2 ──────▶ Phase 3 ──────▶ Phase 4
Phase 1 ──┘           registry +       wiring +        SDK surface +
 stabilize the WIP    connection       dual-mode       hardening +
 restore the build    lifecycle        + auth (OIDC)   docs
                      (the heart)
```

Phases 0 and 1 are independent of each other (intra-module fixes vs. dependent re-pointing) and can proceed in either order or in parallel; Phase 2 needs both. Full deep-dive designs for the Phase 2/3 work live in the Detailed Design page ("Connection lifecycle & registry design", "Wiring & dual-mode launch", "Auth & security").

### Phase 0 — Stabilize the WIP frontier (est. 1–2 days) — **COMPLETE 2026-11-30, commit `ec4da563`**

Fix the defects inside the four new modules so they are internally sound and covered:

- Fix `BinaryPayloadReaderDecoder` (relative `getInt()`); add an encoder/decoder round-trip unit test with Kryo payloads (this is the cheapest possible safety net under everything else).
- De-suspend the client endpoint callbacks; route through an internal `CoroutineScope`.
- Replace the mutex busy-wait with `CompletableDeferred`-based signaling; add a client-side unit test that exercises `invokeCompletionStage` against a mock/in-container session (a `jetty-ws-test`-style in-JVM round-trip is ideal: server endpoint + client invoker in one Jetty instance).
- Declare encoders/decoders + configurators on both endpoints; inject dispatcher/reader/writer via `userProperties`.
- Guard/lock the `operations` map (e.g. `ConcurrentHashMap`; remove entries on completion and on error).
- Log in `@OnError`; close sessions with a proper `CloseReason` on dispatch failure.

**Done when:** `cluster-*` modules build and their tests pass, including at least one true in-JVM WS round-trip (dial → invoke → result → close).
**DONE:** 15/15 green (10 dispatcher + 5 new `JakartaWebsocketRoundTripTest` cases: sync, async-handler, remote exception, unknown-deployment, 10-way multiplexing). Deviations from the original fix list: the client is a programmatic `Endpoint` rather than de-suspended annotated callbacks (the `client-api` artifact only supports Endpoint-based connects, and it kills the signature fragility outright); the fix also surfaced and repaired a latent wire mismatch — the builder emitted compact handler lists while the server sends raw parameter indices — and required a Kryo 2 → 5.6.2 upgrade (Kryo 2 predates Java records; the address DTOs are records).

### Phase 1 — Re-point the dependents, restore the build (est. 2–4 days) — **COMPLETE 2026-12-01, commits `cbb2c016d`+**

Make the whole reactor compile again. This is mostly mechanical with two real decisions:

- `service`/`mongo-dao`: the `rt.exception.*` imports move to their new homes (`sdk-model` exception types already exist — `InternalException` et al.); verify each import rather than mass-renaming.
- `sdk-cluster-transact*`: `SchedulerContext` was deleted with `rt-common`. **Decision (2026-11-30): do not port it — delete it entirely.** The `Context` types are relics of the old design; the transact modules' scheduler wiring is re-pointed away from them, and the scheduler they need is redesigned without the Context machinery (tracked as its own follow-up: a context-free scheduler SPI in `sdk-cluster`). Phase 1 only removes the dead references so the reactor builds; the new scheduler design is not on Phase 1's critical path.
- `jetty-ws`/`ElementsModuleDefaults`/`AppServeModuleDefaults`: delete the JeroMQ config constants and the `rt.*` imports; the cluster block in `ElementsCoreModule` gets rebuilt in Phase 3.
- `service-test`/`AbstractIntegrationTestModule`: re-point to whatever Phase 3 binds; until then, drop the deleted cluster modules from the test graph (integration tests that need the fabric come back in Phase 3).

**Done when:** `mvn clean install` (full reactor, tests included) is green on the branch.
**DONE:** full reactor compiles; 30,650 pre-transact tests + 16,032 transact/unixfs tests green. One real bug found and fixed during verification (`Path.findNodeId()` was hardcoded to `Optional.empty()` — unixfs storage-root resolution never worked post-reorg). Deviations: the transact engine module (`TransactionalResourceServiceModule` binding the rt worker's `TransactionalResourceService`/`ResourceLoader`) was deleted rather than ported — rebuilt with a context-free design in the Phase-2 worker work; the rt-coupled unixfs resource tests that exercised it were removed with it. Environment caveat: the Docker-Mongo test modules (`sdk-mongo-test`, `mongo-test`, `sdk-test-element-*` fixtures) cannot run in this container (no Docker daemon) and are CI-validated.

### Phase 2 — Registry + connection lifecycle (est. 3–5 days) — **IMPLEMENTED 2026-12-01, commit `76316e3b5`; in signoff review**

The missing heart: who knows about which peers, and who dials them.

- `StandardRemoteInvokerRegistry implements RemoteInvokerRegistry` (home: `cluster-client`): consumes the discovery feed (`subscribeToDiscovery`/`Undiscovery`), owns one `InstanceRemoteInvoker` per discovered instance, exposes the snapshot queries, prunes on `onClose`, and re-dials lazily on next use (dial-on-demand; no outbox, matching the plan's decision against reconnect-with-buffering).
- Connection dialing: a small `InstanceConnectionService`-shaped component (or folds into the registry — keep one component unless a second consumer appears) that turns `InstanceHostInfo` into a dialed `JakartaWebsocketRemoteInvoker`, applies connect timeouts, and re-applies discovery addresses in `ws://`/`wss://host:port/cluster/v1` form (`JndiSrvInstanceDiscoveryService` currently emits JeroMQ-flavored addresses — fix its format).
- Server-side metadata publication: a small `ElementMetadataService` bound on the server that answers metadata requests (or pushes `INSTANCE_METADATA` on session open + on change) so the client-side registry has real `InstanceMetadata` to route by. This is also the natural place to grow the future capacity model.
- Wire the dispatcher's `@ElementEventConsumer` methods by explicitly subscribing it to `ElementRuntimeService.RUNTIME_LOADED/UNLOADED` at bootstrap (do not rely on annotation scanning).
- **Restore the cluster health check** (added 2026-11-30 during execution): `checkClusterNodeStatus` in `DefaultHealthStatusService` reporting every node in the registry snapshot — connect addresses into `InvokerHealthStatus.connectedPeers`, per-instance state/load lines into `priorities`, and known-but-not-READY instances surfaced as degraded. Uses only the pre-existing `sdk-model/health` classes; full design in the Detailed Design page ("Health-check restoration").

**Done when:** two instances of `jetty-ws` on one machine, discovery fed by a static host list, complete a remote invocation end-to-end through `RemoteInvokerRegistry`.

### Phase 3 — Wiring, dual-mode launch, auth (est. 3–5 days) — **IMPLEMENTED 2026-12-01, commits `fb6c78fcc`+; in signoff review — CI validating**

- `cluster-client-guice` / `cluster-server-guice` modules following the repo's pairing convention; bind `RemoteInvocationDispatcher`, the registry, discovery (JNDI SRV + a `StaticInstanceDiscoveryService` for tests/local), `KryoPayloadReaderWriterModule` equivalents.
- `deployment-jetty`: programmatic registration of the server endpoint at `/cluster/v1` (decided 2026-11-30 — the WIP's `/remote` path is wrong and gets renamed) with its `ServerEndpointConfig.Configurator` — one line of surface, gated by mode.
- `jetty-ws` `--mode external|worker` flag (joptsimple sibling of the existing `--web-service`): `external` (default) dials peers but does not serve `/cluster/v1`; `worker` also serves the endpoint and hosts deployments. Rebuild the cluster block in `ElementsCoreModule` accordingly.
- Auth (revised 2026-11-30 for the OIDC-era platform): the WS upgrade handshake authenticates with a **minted session** — per the issue #10 phase-5 approach — but the credential story is updated for the OIDC work now on `main`: control-plane/system calls use a per-instance provisioned system user + minted `Session`, while cloud/agent-issued callers present **OIDC machine tokens** (`MachineToken`/`MachineTokenClaims`, #193/#194) validated through `MachineTokenService` with revocation honored via `MachineTokenRevocationDao`. Both credential kinds are checked before the socket is accepted; reject with HTTP 401 before upgrade.
- Restore fabric integration tests in `service-test`/`jetty-ws-test` against the static discovery service.

**Done when:** a two-node cluster runs with auth on, an external node routes a `@RemotelyInvokable` call to a worker node's element, and unauthorized upgrades are rejected.

### Phase 4 — SDK surface, hardening, docs (est. 3–5 days)

- `RemoteElementRegistry` implementation: resolve best invoker for a `RemoteInstanceSelector`, build/caches the dynamic proxy via `StandardProxyBuilder`, exposed to Elements as the remote analog of `ElementRegistry`.
- Observability: per-peer connection metrics, ping/pong idle-timeout tuning, per-frame size cap (the plan's 10 MiB), graceful drain timeout (plan default 30s).
- Wire-protocol doc (`site/` or repo doc): frame layout, envelope types, error semantics, versioning rule for `Envelope.Type` ordinals (never reorder — append only).
- Update `HACKING.md` module synopsis; update elements-manual's cluster pages if present.
- Config keys: replace every `dev.getelements.elements.rt.*` property name with `dev.getelements.elements.cluster.*` (grep-verify none survive); publish the migration table.

**Done when:** the feature reads as a supported subsystem: documented protocol, observable connections, configurable limits, a clean SDK surface an Element author can adopt.

### Explicitly deferred (unchanged from the plan)

- Capacity model (`available`/`total` resource accounting replacing the `quality` double) — transport-independent side-quest, ships after the fabric is whole; `CLUSTER-CAPACITY.md` remains the design.
- Full per-`NodeId` addressing / `ClusterElementLocator` — `RemoteInstanceSelector` + `DeploymentId` covers the current requirement set.
- Classloader isolation for worker-hosted transactional persistence.
- `elements.rt.transport`-style coexistence flag for one release — moot now that JeroMQ is deleted outright on this branch; cutover is a branch-merge decision, not a runtime flag.
