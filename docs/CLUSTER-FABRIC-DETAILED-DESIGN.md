# Cluster Fabric — Detailed Design

**Status:** second-pass deep dive, companion to *Elements Cluster Fabric — Current State & Completion Plan* (which holds the verified current state, the completion plan, and the resolved decision record). Everything here is **DRAFT** for review: the forward-looking designs (connection lifecycle, wiring, auth) are proposals to be greenlit, while the internals chapters document code that already exists on `feature/issue-10-cluster-fabric` (verified by build + test on 2026-11-30).

**Diagrams are ASCII** so they render in the notebook, the repo, and plain terminals alike.

## How to read this document

| If you want to know… | Read |
|---|---|
| What already works today | Companion doc, "What the branch has done" (IN REVIEW) |
| What the wire actually looks like, byte for byte | "Wire protocol specification" below |
| How a call flows end to end | "End-to-end message flow" below |
| How the missing registry/connection layer should work | "Connection lifecycle & registry design" below |
| How the two launch modes differ | "Wiring & dual-mode launch" below |
| What the handshake accepts and how it is checked | "Auth & security" below |
| What proves each piece works | "Test strategy" below |

## System architecture

The fabric is a two-role, one-codebase design: every node runs the same `jetty-ws` binary; a mode flag decides whether a node also *serves* the cluster endpoint. The `sdk-cluster` module is the only thing Element authors see; everything below it is implementation.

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
│  (ServerEndpointConfig│                    │  (registry · discovery ·   │
│   + Configurator)     │                    │   invoker · codec)         │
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
│ RemoteInvocationDispatcher · RemoteInvoker · InstanceRemoteInvoker        │
│ RemoteInvokerRegistry · RemoteElementRegistry · RemoteElementAddress      │
│ RemoteInstanceSelector · DeploymentId/InstanceId · routing strategies     │
│ @RemotelyInvokable · @Dispatch · @Serialize · @ResultHandler/@ErrorHandler│
└──────────────────────────────────────────────────────────────────────────┘
           ▲                                        ▲
           │ PayloadReader/Writer SPI               │ PayloadReader/Writer SPI
┌──────────┴───────────┐              ┌─────────────┴───────────────┐
│   cluster-common     │              │    cluster-common-kryo      │
│ Envelope sealed i/f  │              │ KryoInstance (thread-local) │
│ BinaryPayloadWriter  │              │ KryoPayloadReader/Writer    │
│ Encoder / Reader     │              │ Throwable + UUID serializers│
│ Decoder (magic frame)│              └─────────────────────────────┘
└──────────────────────┘
```

**Where state lives** — deliberately little:

| State | Owner | Lifetime |
|---|---|---|
| dialed session per peer | client registry (Phase 2) | until close/prune |
| in-flight invocation states (coroutines) | per `RemoteInvoker` | per call |
| runtime map (deploymentId → RuntimeRecord) | server dispatcher | until RUNTIME_UNLOADED |
| discovery feed snapshot | `JndiSrvInstanceDiscoveryService` | refreshed each poll |

**Threading model** — server dispatch runs on a virtual-thread-per-task executor (blocking-safe: `FUTURE` dispatch blocks on `Future.get`); the client side is coroutine-based (one `CoroutineScope` per invoker, per-call state objects await `CompletableDeferred`s — the WIP's mutex busy-wait is replaced, see companion doc defect 3).

## Runtime topology: external vs worker nodes

```
        ┌────────────────────────── one Kubernetes namespace / DNS zone ──────────────────────────┐
        │                                                                                          │
        │   EXTERNAL node (default)                       WORKER node (--mode worker)              │
        │   ┌──────────────────────────┐                  ┌──────────────────────────────────┐     │
        │   │ REST API · CDN · admin   │                  │ REST API · CDN · admin (shared)  │     │
        │   │ cluster CLIENT only      │                  │ cluster CLIENT + SERVER          │     │
        │   │ dials /cluster/v1 ───────┼────── WSS ──────▶│ serves /cluster/v1               │     │
        │   │ no deployments served    │                  │ hosts Element deployments        │     │
        │   └──────────────────────────┘                  └──────────────────────────────────┘     │
        │                                                                                          │
        │   discovery: DNS SRV `_elements-cluster._tcp` (JNDI poll) or static host list (tests)    │
        │   address format: ws[s]://host:port/cluster/v1                                           │
        └──────────────────────────────────────────────────────────────────────────────────────────┘
```

| Concern | external | worker |
|---|---|---|
| Serves `/cluster/v1` | no | yes |
| Hosts element deployments for remote dispatch | no (local only) | yes |
| Dials peers, resolves remote proxies | yes | yes |
| Publishes `INSTANCE_METADATA` | yes (on its outbound sessions) | yes |
| Registry prunes dead peers | yes | yes |

Both modes share the *entire* client block; worker adds only the endpoint registration. This is what makes the dual-mode flag a one-line surface change rather than a fork.

## Wire protocol specification

### Frame layout

Every message is one binary WebSocket frame:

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

Encoder/decoder are the `BinaryPayloadWriterEncoder` / `BinaryPayloadReaderDecoder` pair in `cluster-common`. The `PayloadWriter`/`PayloadReader` ride `userProperties` because the WS container instantiates codecs via no-arg constructors — injection happens through an `EndpointConfig.Configurator` (missing them is companion-doc defect 4/5).

### Envelope registry

| Ordinal | Type | Payload record | Direction | Correlation |
|---|---|---|---|---|
| 0 | `NULL` | — | reserved | — |
| 1 | `INVOCATION` | `InvocationEnvelope(id, Invocation)` | C→S | request id |
| 2 | `INVOCATION_RESULT` | `InvocationResultEnvelope(id, mode, param, InvocationResult)` | S→C | request id |
| 3 | `INVOCATION_ERROR` | `InvocationErrorEnvelope(id, InvocationError)` | S→C | request id |
| 4 | `INSTANCE_METADATA` | `InstanceMetadataEnvelope(InstanceMetadata)` | S→C | none (push) |

**Versioning rules (binding once external peers exist):**

1. `Envelope.Type` ordinals are **append-only**. Never renumber, never reuse, never reorder — Kryo payloads are self-describing, but the ordinal is the dispatch key.
2. The magic word changes only when the frame layout itself breaks; a mismatch is a hard reject, not a fallback.
3. New envelope types append new ordinals; old peers that receive an unknown ordinal MUST fail the connection (fail-fast, per the plan's no-buffering stance) rather than drop the frame silently.
4. `InvocationResultEnvelope.mode` (`SYNC` returns the return value; `ASYNC` routes to result-handler parameter `param`) and `param` being the **raw parameter position** are wire contracts — regression-tested.

### Kryo payload conventions

- **Kryo 5.6.2** (upgraded from 2.21.1 in Phase 0 — Kryo 2 predates Java records and could not deserialize the record-based address DTOs). Kryo 5 handles records natively via their canonical constructors; the group moved to `com.esotericsoftware:kryo`.
- `KryoInstance` is `registrationRequired=false` with `StdInstantiatorStrategy` (objenesis) — the wire DTOs are Kotlin data classes with no no-arg constructors — plus default serializers for `UUID` and `Throwable` (`KryoThrowableSerializer` preserves exception type + message + stack frames via `KryoStackTraceElementContainer`).
- Class resolution happens **in the receiving element's classloader** on dispatch (`Class.forName(type, false, elementClassLoader)`). Consequence: a payload type must be visible to the *target element's* classloader, not just the caller's. Types living in the SDK (`Invocation`, DTOs, SDK exceptions) are always safe; element-internal types are only safe if both elements can see them.
- Payload size cap: **10 MiB per frame** (plan default; enforced at the endpoint in Phase 4 with a configurable limit).

### Correlation id lifecycle

`id` is a fresh `UUID` per invocation, minted client-side. It keys the invoker's in-flight map on send and demultiplexes result/error frames on receive. It has **no** relationship to `DeploymentId`/`InstanceId`. A result for an unknown id is logged and dropped (defect: the WIP currently logs at error and leaks the entry — fixed in Phase 0's map rework).

### Message flow: SYNC invocation

```
 Caller        HandlerBuilder      RemoteInvoker         WS (client)        Endpoint          Dispatcher         Element service
   │  echo("hi") │                     │                     │                  │                 │                  │
   │────────────▶│ assemble address,   │                     │                  │                 │                  │
   │             │ serialize @Serialize│                     │                  │                 │                  │
   │             │ params, coerce      │                     │                  │                 │                  │
   │             │ return type         │                     │                  │                 │                  │
   │             │────────────────────▶│ mint id, register   │                  │                 │                  │
   │             │                     │ state, send frame   │                  │                 │                  │
   │             │                     │────────────────────▶│─────────────────▶│ decode frame    │                  │
   │             │                     │                     │                  │────────────────▶│ hand to virtual- │
   │             │                     │                     │                  │                 │ thread executor  │
   │             │                     │                     │                  │                 │ resolve deploy→  │
   │             │                     │                     │                  │                 │ element→service→ │
   │             │                     │                     │                  │                 │ method, invoke   │
   │             │                     │                     │                  │                 │─────────────────▶│
   │             │                     │                     │                  │                 │◀──── return ─────│
   │             │                     │                     │                  │◀────────────────│ result envelope  │
   │             │                     │◀─ demux by id, ─────│◀─────────────────│ (SYNC mode)     │                  │
   │             │ complete the future │ complete deferred   │                  │                 │                  │
   │◀── "hi" ────│◀────────────────────│                     │                  │                 │                  │
```

### Message flow: ASYNC invocation (result/error handlers)

Same dial/send path; the difference is completion semantics. The server synthesizes `java.lang.reflect.Proxy` instances for each `@ResultHandler`/`@ErrorHandler` parameter; each proxy call converts to an `InvocationResultEnvelope` with the **raw parameter index** in `param`. The client's per-call coroutine counts async completions (`BitSet` sized to the handler list) and completes when all handlers have fired or an async error arrives:

```
 Dispatcher                     Element service            Client invoker
     │ create handler proxies        │                          │
     │──────────────────────────────▶│ onResult(v) ─────────┐   │
     │                               │  (param 1)           │   │  InvocationResultEnvelope
     │                               │ onResult(w) ─────────┼──▶  {id, ASYNC, param=2, w}
     │                               │  (param 2)           │   │  → asyncCompleted.set(2)
     │                               │ onError(e) ──────────┼──▶  InvocationErrorEnvelope
     │                               │  (param 3)           │   │  → async consumer + fail-fast
```

### Message flow: FUTURE dispatch

Server blocks on the returned `Future` inside the virtual-thread worker (`ExecutionException` unwrapped to its cause) and replies as a SYNC-mode result. From the wire's perspective it is indistinguishable from a synchronous call — the *dispatch type* is the only hint.

### Error paths

| Failure at | Produces |
|---|---|
| decode (bad magic / unknown ordinal) | connection-level reject; peer fails the session |
| unknown deployment / element / service | `InvocationErrorEnvelope(ServiceNotFoundException)` |
| unknown method or bad parameter types | `InvocationErrorEnvelope(MethodNotFoundException / BadParameterException)` |
| target method throws | `InvocationErrorEnvelope(original throwable, Kryo-preserved)` |
| `FUTURE` completes exceptionally | `InvocationErrorEnvelope(cause)` |
| transport death mid-call | client-side: all in-flight states for that session fail with the close/IO cause (Phase 0 rework) |

## Server dispatch internals

Resolution pipeline in `StandardRemoteInvocationDispatcher.doDispatch`:

```
 Invocation.address
   └─ RemoteElementMethodAddress
        └─ instance() → DeploymentId          ──┐
             runtimeMap[deploymentId]           │ miss → ServiceNotFoundException
        └─ element name[index]                  │ scan runtimeRecord.elements()
             Element + ElementRecord            │ miss → ServiceNotFoundException
        └─ service type#name                    │
             Class.forName(type, false,         │ element's OWN classloader —
               elementClassLoader)              │ preserves isolation
             ElementServiceKey → ServiceLocator │ miss → ServiceNotFoundException
        └─ method name + parameter type names   │
             getMethod(...)                     │ miss → MethodNotFoundException
             BadParameterException on unresolved│
             parameter classes                  │
```

Argument assembly rules:

| Parameter annotation | Bound to |
|---|---|
| `@Serialize` | next wire argument (in order) |
| `@ResultHandler` | synthesized `Proxy` → `InvocationResultEnvelope(param = raw index)` |
| `@ErrorHandler` | synthesized `Proxy` → `InvocationErrorEnvelope` |
| *(none)* | reflection default value (`Reflection.getDefaultValue`) |

Dispatch-type semantics after `method.invoke`:

| `Dispatch.Type` | Server behavior |
|---|---|
| `SYNCHRONOUS` | wrap return in SYNC-mode result, reply |
| `FUTURE` | block on `Future.get()` (unwraps `ExecutionException`), reply SYNC-mode |
| `ASYNCHRONOUS` | no direct reply; result/error handler proxies reply |
| `SUBSCRIPTION` | same as ASYNCHRONOUS (multiple deliveries over time) |

## Client invocation internals

Per-call state (post-Phase-0 design; the WIP's version has defects 1–3/7 from the companion doc):

```
                 invokeCompletionStage / invokeAsync
                              │ mint UUID
                              ▼
                       ┌─────────────┐   register in operations map (ConcurrentHashMap)
                       │   CREATED   │   create deferreds: syncResult?, asyncRemaining BitSet
                       └──────┬──────┘
                              │ send InvocationEnvelope
                              ▼
                       ┌─────────────┐
        ┌─────────────▶│   SENT      │◀─────────────┐
        │  any handler │└──┬───┬───┬──┘              │
        │  proxy fires │   │   │   │                 │
        └──────────────┘   │   │   └── InvocationErrorEnvelope for this id
                           │   │            │ set error, complete exceptionally
            result SYNC    │   │ result ASYNC
                           ▼   ▼
        ┌─────────────────────────────┐
        │  all expectations satisfied │──▶ complete future / AsyncOperation
        └─────────────────────────────┘        remove from map
 
        session error/close ──▶ fail every in-flight state for this session
        cancel() (AsyncOperation) ──▶ best-effort: stop waiting client-side;
                                      server side is NOT interrupted in v1
```

Design points locked in by the confirmed connection model (Q3):

- **One session per peer, multiplexed by `id`** — the invoker is long-lived; per-call state is isolated in the state object so concurrent invocations never share mutable fields. **Landed in Phase 0 as a programmatic `Endpoint`** (not annotated callbacks): `client-api` only exposes Endpoint-based `connectToServer`, it removes all annotation-signature fragility, and `connect()` injects the codec dependencies through the endpoint config's user properties.
- **Coroutines, not threads, for waiting**: `CompletableDeferred` per expectation; the caller's `CompletionStage`/`Future` completes when the deferreds resolve. No busy-wait, no held locks across suspension.
- **Timeouts**: per-call timeout is a Phase 2 requirement (plan §2); the natural implementation is `withTimeout` around the deferred awaits, cancelling the state and removing it from the map.
- **Cancellation**: `AsyncOperation.cancel()` is client-side best-effort in v1 (at-most-once semantics, per the plan); server-side interrupt is explicitly out of scope until a need is proven.

## Connection lifecycle & registry design

The missing heart (companion doc, "What is missing entirely"). Proposed shape:

```
                       JndiSrvInstanceDiscoveryService (or Static, for tests)
                          │ subscribeToDiscovery / subscribeToUndiscovery
                          ▼
              ┌──────────────────────────┐
              │ StandardRemoteInvoker    │     one InstanceRemoteInvoker per
              │ Registry                 │     discovered instance
              │                          │
              │  snapshot queries:       │     ┌──────────────────────────────────┐
              │   getAllInstanceMetadata │────▶│ peer connection state machine    │
              │   getBestRemoteInvoker   │     │ (below)                          │
              │   getAllRemoteInvokers   │     └──────────────────────────────────┘
              └───────────┬──────────────┘
                          │ getBestRemoteInvoker(selector)
                          ▼
              ProxyBuilder / HandlerBuilder ──▶ caller-facing remote proxy
```

Peer connection state machine:

```
      discovery(InstanceHostInfo)          dial (lazy, on first use)
 ┌──┐ ───────────────────────────▶ ┌────────────┐ ────────────────▶ ┌─────────┐
 │  │                              │ DISCOVERED │                   │ DIALING │
 └──┘                              └─────┬──────┘                   └────┬────┘
   ▲                                     │ undiscovery                   │
   │                                     ▼                              ├── success ──▶ READY ─┐
   │                              ┌────────────┐                        │                     │
   │        forget                │  FORGOTTEN │                        ◀── fail/timeout ─────┤
   └──────────────────────────────└────────────┘                        ▼                     │
                                                                        BACKOFF ◀─────────────┘
                                           session closed / onClose event ──▶ PRUNED
                                           (removed from snapshot; next use re-dials lazily)
```

Rules:

1. **Dial-on-demand with coalesced concurrent dials** (plan §2): READY is the only state that hands out an invoker; concurrent first-calls share one dial via a deferred.
2. **No outbox, no buffering** (plan's decision): calls arriving while not READY fail fast with a routing exception; the *next* call re-dials lazily.
3. **Pruning on close**: the invoker's `onClose` publisher (already in the WIP) drives removal from the snapshot; `SimpleRemoteInvokerRegistry`-style snapshot rebuild stays read-mostly for thread safety.
4. **Metadata**: on session open the server pushes `INSTANCE_METADATA`; thereafter on change (Phase 2's new metadata service). The registry's routing snapshot sorts by the metadata's load signal. The `quality` random-double placeholder stays until the capacity model (deferred) replaces it.
5. **Address format fix**: `JndiSrvInstanceDiscoveryService` currently emits JeroMQ-flavored `tcp://` addresses; it must emit `ws://`/`wss://host:port/cluster/v1` (matching the scheme-inference pattern the loader already uses).

## Health-check restoration (added 2026-11-30, Phase 2 scope)

Requested during execution: restore the cluster health check so it reports **all nodes on the cluster**, like the pre-3.0 `checkRemoteInvokerStatus` did. The wire models survived on `main` — `InvokerHealthStatus` (priorities, connectedPeers), `RoutingHealthStatus` (applicationNodeRoutingTable), `DiscoveryHealthStatus` (knownHosts), all carried by `HealthStatus` — so this needs **no sdk-model change** to ship a compatible report.

Old feed vs new feed:

| Old (rt / JeroMQ) | New (WebSocket fabric) |
|---|---|
| `RemoteInvokerStatus` per NodeId+route, priority double | `InstanceMetadata` per instance: id, state, quality, cpu/mem |
| two-tier connection machinery | one session per peer, registry snapshot |
| `getAllRemoteInvokerStatuses()` (deleted with rt) | `RemoteInvokerRegistry.getAllInstanceMetadata()` (Phase 2) |

New check design — `checkClusterNodeStatus(HealthChecklist)` in `DefaultHealthStatusService`:

1. Pull the registry snapshot: `remoteInvokerRegistry.getAllInstanceMetadata()`.
2. Populate `InvokerHealthStatus.connectedPeers` with each READY peer's connect address (format-compatible with the old report).
3. Populate `InvokerHealthStatus.priorities` with one line per instance: `instanceId address: state (cpu%, mem%)` — richer than the old priority string, same slot.
4. Cross-reference `DiscoveryHealthStatus.knownHosts`: instances known to discovery but not READY surface as explicitly unhealthy/degraded entries rather than silently vanishing (the old check marked unreachable known hosts as unhealthy — keep that behavior).
5. The per-peer connection state from the registry's peer state machine (READY / DIALING / BACKOFF / PRUNED) rides along in the report line, giving operators connection-health visibility the old check lacked.

Sequencing: gated on Phase 2 (the registry is the data source; no implementation exists before it). The health check itself is a thin consumer of the snapshot — estimated 1 day once Phase 2 lands, and it doubles as the first real consumer validating the registry's read path.

## Wiring & dual-mode launch

```
 ElementsCoreModule (both modes)                worker-only
 ┌────────────────────────────────┐    ┌────────────────────────────────────┐
 │ cluster-client-guice           │    │ cluster-server-guice               │
 │  RemoteInvokerRegistry →       │    │  RemoteInvocationDispatcher →      │
 │    StandardRemoteInvokerRegistry│   │    StandardRemoteInvocationDispatcher│
 │  InstanceDiscoveryService →    │    │  MetadataService (new, Phase 2)    │
 │    Jndi|Static (config)        │    │  KryoPayloadReaderWriterModule     │
 │  RemoteInvoker provider        │    └─────────────────┬──────────────────┘
 │  KryoPayloadReaderWriterModule │                      │
 └────────────────────────────────┘                      ▼
                                            deployment-jetty: register
                                            ServerEndpointConfig("/cluster/v1")
                                            + Configurator injecting dispatcher
                                            + PayloadReader/Writer into
                                              userProperties
```

- `--mode external|worker` (joptsimple, default `external`) — sibling of the existing `--web-service` option.
- `ElementsCoreModule`'s current dead cluster block (`JeroMQ*` modules) is **replaced**, not patched: the imports are dangling since the `rt-*` deletion.
- Endpoint registration is **programmatic** (a `ServerEndpointConfig`, not a scanning `@ServerEndpoint`), because the Configurator is the only clean way to inject the dispatcher + codec dependencies via `userProperties` (companion doc, defect 5).
- Config keys rename to `dev.getelements.elements.cluster.*` (from `dev.getelements.elements.rt.*`); full migration table ships with Phase 4.

## Auth & security

Credential matrix (per the resolved Q4):

| Caller | Credential | Validated by |
|---|---|---|
| control-plane / system (metadata, health) | per-instance system user + minted `Session` | `Elements-SessionSecret` header on the upgrade request → `SessionDao`/`SessionService` |
| cloud / agent-issued automation | OIDC **machine token** (`MachineToken`, `MachineTokenClaims`) | `Authorization: Bearer` → `MachineTokenService` + revocation check via `MachineTokenRevocationDao` |
| user-initiated cross-instance calls | forwarded caller session | same session validation path |

Handshake sequence:

```
 Caller (external/system)                          Worker node
      │  GET /cluster/v1  Upgrade: websocket            │
      │  Elements-SessionSecret: <minted session>       │
      │  or Authorization: Bearer <machine token>       │
      │────────────────────────────────────────────────▶│
      │                                     validate BEFORE upgrade:
      │                                     1. resolve credential kind
      │                                     2. session → SessionDao lookup
      │                                        token → MachineTokenService
      │                                            + MachineTokenRevocationDao
      │                                     3. reject → HTTP 401 (no upgrade)
      │◀──────────────────────── 101 Switching Protocols ───────────────│
      │◀═══════ INSTANCE_METADATA push ═══════▶                          │
      │════════ Invocation frames (multiplexed) ═══════════════════════▶│
```

Transport security rides Jetty's existing SSL config (`wss://`) — nothing fabric-specific. Frame cap (10 MiB) and idle/ping tuning land in Phase 4.

## Test strategy

```
        ┌───────────────────────────────────────────────┐
        │  two-node integration (service-test)          │  Phase 3
        │  static discovery · auth on · remote proxy    │
        ├───────────────────────────────────────────────┤
        │  in-JVM WS round-trip (jetty-ws-test style)   │  Phase 0–2
        │  server endpoint + client invoker, one Jetty  │
        ├───────────────────────────────────────────────┤
        │  codec round-trip unit tests                  │  Phase 0
        │  dispatcher unit suite (exists: 10 cases)     │  exists
        │  client state-machine unit tests              │  Phase 0
        └───────────────────────────────────────────────┘
```

| Layer | Proves | Gate |
|---|---|---|
| codec round-trip | frame survives encode→decode byte-identically for all envelope types | Phase 0 |
| dispatcher suite | resolution, argument assembly, dispatch types, error mapping | exists (green) |
| client state machine | deferred signaling, demux, duplicate/ooB params, map removal (no leak) | Phase 0 |
| in-JVM round-trip | dial → invoke → result → close over a real socket | Phase 0/2 |
| two-node integration | end-to-end remote proxy call with auth; 401 on bad credentials | Phase 3 |
| leak/idle tests | operations map bounded; sessions pruned on close | Phase 2/4 |

## Risks & mitigations

| Risk | Mitigation |
|---|---|
| Coroutine rework (deadlock fix) changes client semantics subtly | Phase 0's in-JVM round-trip is the acceptance gate before anything else builds on it |
| Kryo crosses classloader boundaries (payload class resolution in target element) | documented convention (types must be visible to the target element); integration test with a second element classloader |
| Unbounded in-flight map on long-lived sessions | `ConcurrentHashMap` + removal on completion/error + leak test |
| Discovery flaps (SRV blips) thrash connections | registry hysteresis: BACKOFF state + debounce on undiscovery before FORGOTTEN |
| Stale metadata routes work to a busy node | metadata push on change + registry re-sort; capacity model (deferred) replaces `quality` |
| Cloud proxies idle-timeout quiet WS sessions | ping/pong tuning in Phase 4; persistent model makes liveness visible |
| WAF/hostile frames | magic + ordinal validation with hard reject; frame cap; auth before upgrade |
