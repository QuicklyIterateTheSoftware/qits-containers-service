# qits-containers

The platform's container orchestrator: one service that starts, stops and remembers every container
the platform runs for itself. Two callers come here since epic qits-628 split regular workspaces off
onto their own runners:

- **qits-workspaces**, for an **admin workspace** — the one live caller of `PlatformBuildkit`'s
  host-socket hand-out — and for the **editor workspace** (`qits-ws-editor-editor`, with
  `IDLE_STOP` when `qits.editor.idle-stop-after` is set); owner `dev-qits-workspaces`, workload
  `workspace`. A regular workspace runs on a workspace runner (`qits-workspaces-runner-daemon`)
  instead and no longer comes here: qits-workspaces refuses a direct placement for one, and its
  database forbids one too (`ck_workspace_direct_only_admin_editor`).
- **qits-projects**, for project agent containers / front desks and for refinements.

CI steps are not among them: every step runs on a `qits-ci-runner` host now, with its own docker and
its own buildkitd, and never through this service (see "qits-ci's pipeline steps are no longer a
fifth" below).

Four modules shelled out to the docker CLI before this service existed — qits-workspaces' workspaces,
qits-projects' refinement agents, and two more — each with its own registry, its own labels, and its
own answer to what happens to a running container when the module restarts. This service is the one
place that answers: **a durable row is written before the container is started, a restart adopts what
is still running, and no code path removes a container that no row names.**

**qits-ci's pipeline steps are no longer a fifth.** They used to run through this service's `ci-step`
workload; now `qits.ci.in-process-executor.enabled=false` (epic qits-443) and every step is started
by a `qits-ci-runner` on its own host, with its own docker and its own buildkitd. qits-ci does not
call this service for a step any more — not through the client, not through the docker CLI.

    ./mvnw verify                  # a clone alone, green — no monorepo, no docker, no credentials
    ./mvnw verify -DskipITs=false  # adds the packaged surface, and the real-docker adoption proof

## Layout

| Module | What |
|---|---|
| `core/` | The domain: the registry rows, the sweeps, the spec fingerprint and the label facade (`spec/ContainerLabels`). An internal jar of this repository. It owns the datasource, the persistence unit and the Flyway lineage. |
| `client/` | What a consumer depends on to **call** this service: the wire records, the four-outcome answer and the HttpClient behind them. It depends on `core` **not at all**. |
| `client-contracts/` | The consumer pact kit for `client` (qits-1163): rows on the recorded provider states, drives that run the real `ContainersClient` against the pact mock, and the scan of a consumer's classes that picks its rows. A consumer takes it at test scope. |
| `service/` | The deployable: the REST surface under `/containers/api`, the driver's wiring (`dockerhost/DriverProducer`), the machine guard, the boot steps. |

**The docker layer lives in its own jar**, `eu.wohlben.qits:qits-containers-driver`, released from
`components/qits-containers/qits-containers-javalib` and pinned in the root pom
(`qits.containers-driver.version`). It holds the workload spec and its lifecycle policies
(`eu.wohlben.qits.containers.driver.spec`), the argv and the process runner (`driver.docker`), the
`ContainersDriver` seam with the real `DockerContainersDriver` and `DockerSocketGroup`
(`driver`), and the pure GC decisions this service's `ImageGc` and `VolumeGc` delegate to
(`driver.gc`). It is plain Java with no CDI, no config file and no Jackson, so a runner that holds a
docker socket embeds exactly the code this service runs (qits-623). `core`'s
`SpecFingerprintGoldenTest` pins every stored `spec_hash` against it: a bump of the jar that moved
one would recreate every container on its next ensure.

**`qits.containers.` is this service's `LabelNamespace`.** The driver takes its label namespace as a
constructor argument; `spec/ContainerLabels.NS` is this service's choice, and `DriverProducer` passes
it. Every label this service writes, the builder stamp `qits.containers.buildkit.config`, the
owner-label refusal (a `qits.containers.*` key in a spec's `extraLabels` is a 400) and the volume
collection's `managed-no-row` class are all read off it. Another embedder on the same host passes its
own namespace and never this one: a volume labelled `qits.containers.managed=volume` that no row
claims is one this service removes.

The directories are short and the artifactIds are namespaced (`qits-containers-*`): generic
coordinates like `eu.wohlben:core` would collide in the shared `~/.m2` that every workspace
container mounts.

`client/` not depending on `core` is the boundary worth defending. A caller wants a few records and
an HTTP client; `core` carries entities, a Flyway lineage and datasource defaults at ordinal 100,
and every one of those would arrive in qits-ci, qits-workspaces and qits-projects the day they
depend on it.

## The boundary

**qits-containers runs containers on behalf of an owner. It decides nothing about what should
run.** A caller says which workload belongs at which place, and under which lifecycle policy; the
image, the command and the schedule are the caller's knowledge and stay there.

Two things are deliberately outside it:

- **Deployed applications.** qits-platform-deployments owns those, and it must keep owning them: the
  deployer has to survive the platform being down, including this service.
- **Anything a container talks to.** Containers dial out to stable DNS aliases and re-dial on their
  own, which is what makes a restart of this service invisible to traffic that is already flowing.

**One container is the exception, argued the way the shared volumes are: the platform builder.**
`PlatformBuildkit` ensures a buildkitd container (`qits-buildkitd`, pinned
`qits.containers.buildkit.image`, state volume `qits-buildkitd-state`) at boot — warned about,
never failed on, claimed by no row — and hands its address to every workload that declared the
docker socket as `BUILDKIT_HOST`, unless the caller sent the key itself. It is not a workload this
service decided to run for somebody; it is infrastructure of the build plane, exactly as the shared
maven volume is infrastructure of the builds — and it exists so that "builds an image" stops
implying "holds the host's docker socket". The wrapper's `qits-buildkit-plan.md` carries the whole
migration.

**The CI build plane is the runner's own buildkitd now, and the only confirmed caller left is an
admin workspace's socket.** qits-ci used to spell "buildkit is switched off" as an empty caller-sent
`BUILDKIT_HOST` — the one value `handOut` had to let win, empty included — on the `ci-step` workload
it launched here. That kill switch is history: with `qits.ci.in-process-executor.enabled=false`
(epic qits-443) qits-ci never launches a `ci-step` workload here to hand an address to, and a
`qits-ci-runner`'s steps carry their own `buildkitd` on their own host, outside this service
entirely. `handOut`'s caller-wins/empty-wins rule still stands, and `PlatformBuildkit.handOut` still
hands `BUILDKIT_HOST` to any workload whose spec sets `hostDockerSocket` — reading the code rather
than assuming it: qits-workspaces' `WorkspaceContainerFactory` sets it for an **admin workspace**
only (`container.hostDockerSocket(true)` guarded by `adminWorkspace(rowId)`,
`WorkspaceContainerFactory.java:1059-1060`), and that is the one live caller today. qits-projects'
`RefinementContainerFactory` and `AgentContainerFactory` do not set it — their own tests assert
`hostDockerSocket()` is `false` on the spec they build
(`RefinementContainerFactoryTest.java:79`, `AgentContainerFactoryTest.java:392`) — so a refinement or
a project agent container never requests this builder. This paragraph used to say project agents and
refinements relied on it too; that is not what the code does, and the builder stays in place pending
a decision rather than because anything but an admin workspace still needs it.

## The registry, and what a restart does

`core/control` is the state machine, and it is proved end to end against a scripted driver rather
than a daemon.

- **`ContainerRegistry`** — `ensure`, `stop`, `touch`, `logs`, `delete`, `destroyAll`. Every one of
  them writes the row before it calls docker, and no transaction spans a docker call. `ensure`
  stores the spec **without its environment** and hashes a canonical form **with** it, so a rotated
  credential is a change the registry can see without ever having stored one. A run docker refuses
  is re-inspected: a container carrying the row's own name is a previous attempt that died before
  recording itself, and it is adopted rather than replaced.
- **`BootSweep`** — a restart adopts what is still running, settles what stopped according to its
  policy, and replays a delete that never finished. Docker being down at boot is a warning and not a
  failed start.
- **`ContainerObserver`** — one ticker, one `ct-worker`, rows only. A running workload is demoted
  after two consecutive passes agree its container is gone; one that comes back recovers, with the
  original failure text kept under the recovery. `IdleSweep`, `VolumeReconcile`, `MaxAgeGc` and
  `RowPrune` run on the same worker, so there is one concurrency model rather than five.

**`destroyAll` is what a consumer's boot reap becomes**: an owner's own rows, filtered by
`createdBefore`. Never a listing by label — that is the reap this repository exists to remove.

## The surface

Everything lives under `/containers/api`, and a **place** is `{owner}/{workload}/{ref}`.

    PUT    /containers/{owner}/{workload}/{ref}      {spec, policy, recreate}  -> the place
    GET    /containers/{owner}/{workload}/{ref}      the place, 404 only when no row names it
    GET    /containers/{owner}[/{workload}]          this owner's places, from the ROWS
    POST   /containers/{owner}/{workload}/{ref}/stop | /touch
    GET    /containers/{owner}/{workload}/{ref}/logs?tail=N     bounded, and works while EXITED
    DELETE /containers/{owner}/{workload}/{ref}?volumes=&logs=  idempotent; the tail comes back
    DELETE /containers/{owner}/{workload}?createdBefore=<ISO>   the boot reap; the instant is REQUIRED
    PUT|GET|DELETE /volumes/{owner}/{name}

One envelope answers about a place: `{id, containerName, state:{desired,observed}, endpoint:{…},
specHash, created}`. `endpoint.proxy` is null today and is there because the data plane arrives
behind it. Errors are typed: 409 `SPEC_CONFLICT` for a recreate a run-once policy cannot answer,
409 `NAME_TAKEN` for a container name a live workload of another place holds, 409 `IMAGE_MISSING`
for an image nothing published, 400 `INVALID` for a value that will not go into an argv. **A failed
read is a 5xx and never a 404** — a caller that read 404 would conclude its workload was never
started, and start a second one.

**A place that was deleted can be started again, immediately and under the same name.** The name is
derived from the place, and V3 made it unique among live rows only — so a settled row keeps the name
it ran under for history while the name itself is free the moment the place is. V1 held it until the
row prune (P7D), which refused every delete-then-ensure a consumer runs as an uncoded 500.

**`createdBefore` being required is the boot reap's whole shape.** An owner passes the instant it
came up, so what it started afterwards — including while the sweep runs — is not in the set.

### The private edge (qits-1991)

`spec.privateEdge: true` asks for one thing the caller cannot spell itself: join the `qits-private`
overlay (attachable, encrypted, created by qits-deployments) and resolve through the private edge's
swarm VIP on it first, then through the host's own upstream servers. qits-workspaces sets it for
DIRECT admin workspaces. Absent and `false` are the same, and the client omits a null, so a caller
that never heard of the flag sends the body it always sent.

It is resolved **at every run** by `dockerhost/PrivateEdgeResolver`, off this service's own docker
daemon, and handed to the driver as `ContainerSpec.extraNetworks` and `ContainerSpec.dns` — never
stored, never hashed. So a flagged spec and its unflagged twin answer the same `specHash`, turning
the flag on recreates nothing (a running container takes the edge at its next run), and an edge
redeployed onto a new VIP moves no row. Every step degrades to today's behaviour with a warning and
none fails the run: no `qits-private` network is no join and no resolver (a join to a missing
network would fail the run itself); no single swarm service for the preferred application, or no
VIP of it on the overlay, is the join with the host's resolvers; and no `# ExtServers: [...]` line
in this container's `/etc/resolv.conf` is the same. **The resolver list is `[vip, upstream...]` or
nothing** — `--dns` replaces the upstream rather than adding to it, so a VIP-only list would answer
every public name REFUSED.

**Which resolver's VIP goes first is `applications`, an ordered preference (qits-2304)** —
`qits-dns,qits-edge-overlay,qits-edge-private` shipped. qits-dns, the platform's own resolver, goes
first since qits-3261; without a qits-dns service the walk skips it. qits-edge-private is the
WireGuard tunnel edge; it redeploys stop-first and leaves a 90-180s gap where a lookup falls through to an unroutable public
answer. qits-edge-overlay is start-first on the same overlay and answers the same label-and-VIP
question, so it replaces qits-edge-private as the first resolver the moment it exists, with no gap
of its own. The walk tries each application in order: one with **no** swarm service at all is
skipped (the ordinary state of qits-edge-overlay before it is deployed), but any other failure for
an application — several services, no VIP of it on the overlay, the lookup itself refused — stops
the walk with no resolver rather than falling through, so a passing docker hiccup never flips a
container onto the fallback edge and back. `application` alone still names the tunnel edge's
identity; `applications` empty falls back to it, the pre-qits-2304 shape.
qits-bootstrap's `PrivateEdgeResolvers.APPLICATIONS` walks the same three; qits-deployments and
the system runner's `PlatformDns` already name qits-dns alone. The four names are
`qits.containers.private-edge.{network,application,applications,resolv-conf}`.

### Who may call

Every route, reads included. The rest of the platform guards its writes and leaves its reads open
because a person reads through the gateway; nothing here is read by a person, and an inventory of
running containers is as much a module's own as the containers are.

The `{owner}` in the path must be the machine token's **subject, whole**: qits-idp mints
`dev-qits-ci` and `prod-qits-ci` as two client ids, and that environment prefix is exactly what
keeps two environments sharing one docker daemon out of each other's rows. Until the platform-wide
gate `qits.auth.machine.required` is on — it ships off, as it does everywhere — the path owner is
trusted and no bearer is needed.

`dev-qits-ci`/`prod-qits-ci` is now a naming example rather than a live caller: the `ci-step`
workload and that owner's rows are history, since qits-ci stopped calling here (see "The boundary").
Nothing sweeps them out — the existing rows age out through `RowPrune` like any other owner's, on no
schedule of their own.

## The client

`client/` is what a consumer depends on to call all of the above. One class, four answers, no
framework:

    ContainersClient client = new ContainersClient(url, requestTimeout, ensureTimeout, tokens);

    switch (client.ensure(owner, workload, ref, EnsureRequest.of(spec, policy))) {
      case Created(var place) -> …   // 201, the place is new
      case Ready(var place)   -> …   // 200, it was already there
      case Refused(int s, String code, String m) -> …   // it said no
      case Unreachable(String cause)            -> …   // nothing answered
    }

**`REFUSED` and `UNREACHABLE` are never one thing.** A refusal is evidence about the request; an
unreachable service is evidence about nothing at all. A caller that read the second as the first
would conclude its workload was never started and start a second one — which is the failure this
whole service exists to remove, arriving through its own client. There is deliberately no
`retryable()`: two of the four warrant another attempt and they warrant differently-shaped ones.

`ensure` gets its own deadline because it may be pulling an image; everything else shares one, and
every method takes a `Duration` of the caller's. The client never throws.

### Wiring it up

The defaults ship in the jar at ordinal 100 — `qits.containers.url`,
`qits.containers.client.request-timeout`, `qits.containers.client.ensure-timeout` — so a consumer's
producer names keys rather than values:

```java
@ApplicationScoped
class ContainersClientProducer {
  @ConfigProperty(name = "qits.containers.url") String url;
  @ConfigProperty(name = "qits.containers.client.request-timeout") Duration request;
  @ConfigProperty(name = "qits.containers.client.ensure-timeout") Duration ensure;
  @Inject MachineTokens tokens;   // the consumer's own; TokenSource.none() until the gate is on

  @Produces @Singleton
  ContainersClient client() {
    return new ContainersClient(url, request, ensure, () -> tokens.forAudience("qits-platform"));
  }
}
```

**The producer is the consumer's job and the jar brings no container to do it.** That is what keeps
`quarkus-arc` and every OIDC extension out of this jar, and it is what lets a daemon with no CDI
construct one with `new`. `TokenSource` is asked per request, so a consumer's own caching decides
when a token is stale; empty is the shipped posture, because the service's gate ships off.

A fifth, optional constructor argument takes a `QitsHttpClients` and wraps the client's own
`HttpClient` through it — a CLIENT span and `X-Qits-Caller` on every call, the same two things a
REST client gets from Quarkus and this one otherwise would not:

```java
@Inject QitsHttpClients clients;
…
return new ContainersClient(url, request, ensure, () -> tokens.forAudience("qits-platform"), clients);
```

The four-argument constructor still builds the same client unwrapped — nothing that already calls
it has to change.

### What a native consumer registers

`ContainersJson` builds its **own** `ObjectMapper`, for the reason `CanonicalJson` does — a
consuming application's `ObjectMapperCustomizer`s must not reach what this client puts on a wire —
and that mapper is invisible to the build step that scans for what needs reflecting on. So a
deployable that native-image-compiles owes the wire records a registration, exactly as it owes
qits-eventstream one (`EventWireReflection` is the worked example, and what it cost when it was
missing is in its javadoc: a green build, a failure on every call, one WARN).

The list is closed and every entry is nested in one class, so it is a paste rather than a
derivation:

```java
@RegisterForReflection(targets = {
    ContainersWire.EnsureRequest.class, ContainersWire.Spec.class, ContainersWire.Policy.class,
    ContainersWire.Security.class, ContainersWire.VolumeMount.class, ContainersWire.SharedMount.class,
    ContainersWire.Recreate.class, ContainersWire.PolicyType.class, ContainersWire.PullPolicy.class,
    ContainersWire.Envelope.class, ContainersWire.State.class, ContainersWire.Endpoint.class,
    ContainersWire.Listing.class, ContainersWire.LogTail.class, ContainersWire.DeleteOutcome.class,
    ContainersWire.Destroyed.class, ContainersWire.DestroyAllOutcome.class,
    ContainersWire.VolumeEnvelope.class, ContainersWire.ErrorBody.class,
    ContainersWire.Desired.class, ContainersWire.Observed.class, ContainersWire.VolumeState.class})
public final class ContainersWireReflection {}
```

Both directions are on it, and a record this consumer only *sends* is as dependent on it as one it
reads: the failure is on the writing side too, where an unregistered record has no components to
find. A JVM test cannot catch a missing entry — on a JVM these types reflect whether anyone
registered them or not — which is why the list is written down here rather than discovered.

### Pacting your use of it (qits-1163)

A call `ContainersClient` makes on your behalf is **your** pact: you are the consumer, this
service is the provider, and the file is `pacts/<your-repo>_qits-containers-service.json` (two
parts, because the client is published from the provider's own repository). Every interaction
carries `comments.references.qits-via` = `{repository: qits-containers-service, artifact:
eu.wohlben.qits:qits-containers-client, version: <client version>}`. Take the kit at test scope, at
the **same version** as the client (it brings the client, `qits-pact-consumer` and
`qits-containers-golden-masters` along):

```xml
<dependency>
    <groupId>eu.wohlben.qits</groupId>
    <artifactId>qits-containers-client-contracts</artifactId>
    <version>${qits.containers-client.version}</version>
    <scope>test</scope>
</dependency>
```

```java
class ContainersPactTest {
  // Scans target/classes for ContainersClient calls; the pact holds those features' rows only.
  static final ContainersClientPact.Builder CONTAINERS =
      ContainersClientPact.forConsumer("qits-workspaces-service");

  @Test void everyRecordedRowRunsTheRealClient() { CONTAINERS.runRecorded(); }
  @Test void theCommittedPactIsWhatTheRowsWrite() { CONTAINERS.pact().compareOrWritePactFile(); }
}
```

The scan reads the constant pools of your compiled main classes, so the pact follows your code: a
new call adds its rows, a call to a method the kit has no rows for fails the test. What a class
file cannot show is added by hand — `.uses(Feature.DELETE_WITH_VOLUMES)` for a
`delete(..., true, …)`. `-Dgolden.update=true` writes the file. Rows whose provider state is not
recorded yet stay out of the file (`CONTAINERS.unrecorded()` names them) and join it once this
service records the state.

## The data plane

**A container that dials home can be reached, and it needs no address of its own.** This is the
reverse tunnel qits-workspaces-service and qits-projects-service each carry a copy of, ported here
once (`service/…/proxy/`) and **switched off**: `qits.containers.proxy.enabled` ships `false`.

    ws  /containers/tunnel/{rowId}          the control socket, dialled by the container
    ws  /containers/tunnel/stream/{nonce}   the dial-back, one per parked connection

`ContainerTunnels` binds a **loopback** `NetServer` per registry row and hands out
`ProxyOrigin(client, port)`. A caller connects there; the connection is parked; the container is
asked over its control socket to come and collect it by nonce; it dials the stream path back and the
two are married into a byte pipe. Three properties are the whole design and none is an optimisation:

- **The origin's `HttpClient` travels with its port and must be used.** An ephemeral port is reused,
  so a pool keyed on `(host, port)` can hold a connection wired through to the *previous* tenant of
  that port — here a cross-owner read into another module's container. Each tunnel owns its client
  and is closed with it.
- **The nonce is the dial-back's whole authentication**: host-minted, single-use (an atomic map
  removal), short-lived, and bound to the row it was sent to. Unknown and already-claimed both get a
  bare 404.
- **Bytes, not framed requests**, which is what lets a WebSocket upgrade traverse a tunnel unchanged.
  The stream route is raw Vert.x for exactly one reason: websockets-next' connection has
  `sendBinary` and no `writeQueueFull`/`drainHandler`, and a byte tunnel with no backpressure signal
  is an unbounded heap buffer.

**The control socket authenticates, and that is where this departs from what it was ported from.**
Both sources name their caller with a path parameter and check nothing, so anything on the platform
network can claim to be any project's or any workspace's daemon — a weakness both repos record and
carry because containers are already running against those contracts. This one is fresh, so the row
id in the path is the *claim* and `X-Qits-Tunnel-Secret` is the evidence.

**`TunnelProtocol` is append-only.** Its paths and frame names are baked into a container's
environment at creation and only a recreate re-injects them, so a value that changed meaning would
break every container already running.

### What a restart needs from it: nothing

All of this is in memory and rebuilt lazily. The durable fact this service keeps is **which
containers exist** — that is what the rows are — and a socket is not that kind of fact: it dies with
the process at both ends. So a restart re-adopts the containers, the daemons re-dial, and the first
request binds a listener again. Nothing here is reconciled with anything and nothing may be
persisted "for" it.

### What round 2 owes

- **A consumer.** qits-workspaces and qits-projects own their proxy routes for now, and neither was
  ported: what a route needs is the origin, and the origin is what this ships. `endpoint.proxy` is
  still null on the envelope, and it is what a migrating consumer will read.
- **The secret on the ensure envelope.** `ContainerTunnels.issueSecret` mints one; nothing calls it
  yet, because handing it to a container is a change to the wire both the client and the service
  restate, and that lands with the first consumer.
- **A durable-secret decision, whose default is already chosen.** A column on the row would survive a
  restart of *this* service — at the cost of a migration and of storing a live credential in the one
  table whose design decision is that it stores none. **Re-issue on adopt** is the restart-safe
  answer and needs no schema: the boot sweep already adopts every row whose container is still
  running, which is exactly the moment a fresh secret can be handed over. What it needs is one frame
  in the protocol for telling a running container its new secret.

## Garbage collection

Four routes clean up what the platform's builds and containers leave on the host. They are the
platform's rather than an owner's — an image is named by no owner — so they carry the machine role
and **no owner guard**, and every policy value arrives in the body from
qits-platform-orchestrator, which reads the pins once per run and hands them to every deleter.

    GET  /containers/api/gc/usage           docker system df, as four stores of four numbers
    POST /containers/api/gc/images          {dryRun, minAge, keep[], keepPrefixes[]}
    POST /containers/api/gc/volumes         {dryRun, minAge}
    POST /containers/api/gc/build-cache     {dryRun, keepStorageBytes}

The image listing is `docker image ls --all`, which is not a detail: on the containerd image store
a plain listing prints **no** `<none>` rows at all, so 55 dangling images survived two collection
runs before anyone noticed.

**Images are kept by four rules, checked in order, and removed only if none of them speaks:**
`in-use` (a container was created from it, running or not), `live-row` (a live registry row names
it), `pinned` (a `keep` entry or a `keepPrefixes` match), `too-young` (built inside `minAge` — which
is what protects an image a CI step has built and not yet pushed). Everything else goes, dangling
and tagged alike.

Removal is never forced and never a `prune`, and it takes two shapes because docker has two
answers: a **dangling** image goes by `docker image rm <id>`, a **tagged** one by
`docker image rm <every tag it carries>` — an id that more than one reference names is refused with
`must be forced`, and two tags of one repository are two references. Untagging them all in one call
removes the image on the last.

**Volumes: only dangling ones are candidates**, and only three classes of them are removed —
`managed-no-row` (ours, and no row claims it), `buildx-state` (a dead builder's cache store) and
`anonymous` (docker's own 64-hex name). Everything else dangling is kept as `unmanaged`, which is
this repository's first invariant read for volumes: what this service cannot account for is
somebody else's.

**Build cache** is pruned down to `keepStorageBytes` on the host builder and to
`builderKeepStorageBytes` inside every `buildx_buildkit_*` container — the second is optional and
falls back to the first, and it is there because a bootstrap builder is only useful while a
bootstrap runs, so the platform keeps it far smaller than its own cache. The host prune is
`--all`: **keep-storage is the policy, `--all` is the candidate set** — without it a prune only
considers dangling cache records, which freed 4 GB of a 40 GB cache on the run that found this.
`--all` offers every record no build is using; how much survives is still the keep-storage, LRU,
and a record an in-flight build holds is untouchable either way. A builder that fails costs itself
a row of the answer and never the call.

**No row is written, updated or deleted by any of it.** Two of the four read rows, and only to
protect something: the image sweep keeps what a live row names, and the volume sweep keeps what a
row claims. A collection that could write a row would be able to erase the record of what it
removed.

Everything is reversible before it happens: `dryRun` reports exactly what a real run would do, and
a body that forgot the field **is** a dry run.

## Direct ingress (qits-3260)

`containers.qits.<domain>` is served by the private edge today. With `qits-ingress-core` the service
takes its callers itself, so the edge can leave. Two switches, one release each:

| `deployments.yml` | What happens |
| --- | --- |
| no `tls` key | Plain HTTP on 8080 behind the edge, no gate. |
| `tls: wildcard` (now) | The deployer hands over the platform certificate. At run time the library turns on TLS on 443 (`certificate_reload: restart`), the gate on 8080 and 443, CORS, 421 for a TLS request to another name, and a 5 s shutdown delay. The edge still owns the name and proxies to 8080 with a bearer, which the gate accepts. |
| `tls: wildcard` and `ingress: direct` | The cutover: qits-dns points the name at the service. Nothing changes inside it. |

**The gate** accepts a `qits-platform` JWT, a `qits_tok_` (as a bearer or a Basic password,
introspected at idp with this service's own idp client), `Basic oauth2:<JWT>` and a Basic client id
and secret. The routes always see `Authorization: Bearer <JWT>`, so `@RolesAllowed` judges as
before. Without a credential only `/containers/q/health/*` answers, and the paths below; anything else is
401. If idp cannot be reached, the answer is 503. Inbound `X-Qits-*` headers are dropped unless the
caller holds a `qits:system` JWT.

**One anonymous path, no session path.** `/containers/tunnel/stream/*` is the tunnel's dial-back: it
authenticates by its single-use nonce alone and never sent a credential, so it stays open. It is
dormant while `qits.containers.proxy.enabled` is off. The control socket
(`/containers/tunnel/{rowId}`) carries a `qits:system` JWT and keeps its `X-Qits-Tunnel-Secret`
header, which the gate keeps for a `qits:system` caller.

**The bootstrap's junk-bearer probe.** It still gets its 401, but now from the gate, so the probe no
longer warms the oidc tenant's keys. The first real bearer fetches them.

**What the native image resolves.** A native image reads `application.properties` (and
`META-INF/microprofile-config.properties`) at ordinal 0; the JVM build at 250. A line there for one
of the library's keys could hold in every test and not ship. `NativeConfigResolutionTest` resolves
the configuration the way the native image does and fails on such a line.

**Every caller, proven on 8080 and 443** (`ingress/IngressCallersTest`), in the credential form its
code sends:

| Caller | Credential | What the test does |
| --- | --- | --- |
| qits-workspaces-service, qits-projects-service, qits-orchestrator (`ContainersApi`, `GcContract`) | their client-credentials JWT (`qits:system`) | a workload read reaches the route (its 404) |
| qits-bootstrap's seed (wire alias) | `qits:system` JWT; a junk bearer as its readiness probe | the JWT reaches the route; the junk bearer still gets the 401 the probe waits for |
| An agent reading a workload | a `qits_tok_` (`qits:agent`) | reaches the route |
| The tunnel's dial-back stream (`/containers/tunnel/stream/*`) | none, a single-use nonce | the route answers (404 for an unknown nonce), not the gate |
| The deployer's probe | none | `/containers/q/health/ready`; everything else, the control socket included, is 401 |

The gate's idp calls are in the idp pact, made by the library's own `IdpCalls` in
`IngressIdpPactTest`.

**Revert:** delete `tls: wildcard`, or set `QITS_INGRESS_TLS_ENABLED=false` with `qits deployments
settings set` and deploy again.

## What is deliberately *not* here yet

- **Retiring this service.** Its callers today are qits-workspaces' admin workspace and editor
  workspace and qits-projects' project agent containers / front desks and refinements (epic qits-628);
  a regular workspace and every CI step bypass it entirely now, on their own runners. Taking it out of
  the estate altogether is a later campaign of its own — its API, its client jar and the published
  `qits-containers-client`, and the label namespace are all unchanged until then. The front desks are
  the next piece to leave: qits-767 (campaign qits-768) moves them off, and qits-workspaces' and
  qits-projects' other callers stay as they are.

## Deploying it

Nothing builds on a push any more. **Releasing is opening a release request** — `POST
/projects/api/repositories/<repoId>/release-requests` — which folds the named branches onto
`release/<id>`; `.config/qits/ci-event-release-request.yml` builds that fold and its green gating
verdict is what lets qits-projects stamp the CalVer, tag, and publish `SCMRelease`. Only then does
`.config/qits/ci-event-release.yml` build `docker/Dockerfile` — a Mandrel builder stage that
native-compiles `service`, a `ubi-minimal` runtime stage that carries the binary **and the docker
CLI** — and push it as `qits/qits-containers:<version>`. Both files' builds pass
`--build-arg QITS_DOMAIN=…`, because the four platform jars this repo takes exist only on the
platform's own Maven repository, `https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven`, which
answers 401 without the commissioned client the same builds pass as a secret.

**Neither pipeline can be one step**, because no build image carries both a JDK and the docker CLI:
the suite runs on `maven-base`, the image build on `ci-base`. The QA pipeline adds a third step for
the userflow bundle, which gates like the other two. The release pipeline publishes **two** things
— `qits-containers-client` and the image — which makes it a dual maven+docker release; `AGENTS.md`
says what that costs. `core` is not published: it is an internal module carrying the registry, the
entities and the Flyway lineage, and nothing outside this repository consumes it (qits-workspaces
and qits-projects take only the client). Its released versions age out through the registry's
SBOM-closure collection.

`.config/qits/deployments.yml` is the deploy answer: **an environment service**, with
`resources: postgresql:db, postgresql:eventstream:qits_containers_eventstream` and the health gate at
`/containers/q/health/ready`.

**One port, 8080**, for all of it — `/containers/api/**` (JAX-RS), `/containers/tunnel/**` (the data
plane's sockets) and `/containers/q/**` (health, OpenAPI) are three route stacks in one process, not
three listeners. The tunnels this service binds for itself are **loopback** and are not this port.

### What a deployment must set

| Env | Why it is not defaulted |
|---|---|
| `QITS_RESOURCE_DB_URL` / `_USERNAME` / `_PASSWORD` | The registry. Nothing is defaulted, so an unset triple is a boot failure at Flyway rather than an orchestrator answering from a database nobody meant. On the platform these are not set by hand: `.config/qits/deployments.yml` declares `resources: postgresql:db` and qits-deployments injects all three before the container starts. |
| `QITS_RESOURCE_EVENTSTREAM_URL` / `_USERNAME` / `_PASSWORD` | The event bus client's own store, on the same contract — `resources: postgresql:eventstream:qits_containers_eventstream`. The resource must be named `eventstream`, because the variable names follow the resource name, and it must name its database, because the derived default is the one `db` already took. |

**Refusing to boot without a database is deliberate.** The rows are the only record of which
containers may exist. An orchestrator that came up on an empty store it invented would see every
running container as named by no row — which is precisely the state the adoption rule exists to
prevent it from acting on.

### The docker socket, which is a decision rather than a default

**The socket is not in the image, and it is the deployment that grants it:**

    -v /var/run/docker.sock:/var/run/docker.sock --group-add <the socket's gid>

The mount hands this container control of the host's daemon, which is root-equivalent, so it is an
explicit act rather than something baked in. `--group-add` is the other half of the same act: the
image runs as UID 1001 in group 0 and the socket is `root:docker` 0660, so without the daemon's group
the CLI is present and every call is a permission denial — which reads like a broken image and is
not. Neither is a key in the deployment grammar; both are run-args.

Without the socket the service still starts and still serves. That is the boot stance below, not an
oversight: a host that has just rebooted has this service up before its docker.

**A workload that declares the bind gets the same second half, and it does not ask for it.** A spec
with `hostDockerSocket` renders `-v /var/run/docker.sock:…` *and* `--group-add <the socket's gid>`,
where the gid is read off the socket by this process (the driver jar's `DockerSocketGroup`, overridable
with `QITS_CONTAINERS_DOCKER_SOCKET_GROUP`) — the same `unix:gid` the platform bootstrap reads when
it decides which group to start this service in. The reason is the paragraph above, one hop out: a
container holding the bind and running as anybody but root is refused on `connect`, so the mount
alone is a puzzle rather than a privilege. qits-ci never met it because its opted-in steps run as
the image's own root; qits-workspaces' admin workspaces do, because a workspace container runs as
the host uid.

It is **not** a spec field, deliberately: the group is a fact about this host rather than a request,
so no caller can name one, and it is rendered inside the socket's own arm — a workload that did not
declare the bind joins no group whatever the host's is. A host with no socket at that path answers
blank and renders no flag at all, which is the argv this service shipped before the group existed.

### What else a deployment may set

Everything else has a shipped default and a deployment overrides what it means to:
`QITS_AUTH_MACHINE_REQUIRED=true` turns the gate on — one platform-wide gate, shipped off, and the
audience it validates against is the shipped `qits-platform`, the one audience every token qits-idp
mints carries, so there is no per-environment one to name. `QITS_CONTAINERS_INSTANCE` distinguishes
two instances in `docker ps`; `QITS_CONTAINERS_NETWORK` and `QITS_CONTAINERS_SHARED_VOLUMES` name
what the boot step makes sure of; `QITS_CONTAINERS_PROXY_ENABLED=true` switches the data plane on,
and no deployment sets it yet.

`QITS_RESOURCE_IDP_URL` / `_CLIENT_ID` / `_CLIENT_SECRET` are the `idp:client` resource
`.config/qits/deployments.yml` declares (id `<env>-qits-containers`), already read by
`DockerCredentials` for image pulls. The token this service PRESENTS to its peers
(qits-543/qits-1328) is the same credential, read a second time by the named `quarkus-oidc-client`
`qits`: its own `qits:system` bearer, minted by client credentials and spent by the qits-eventstream
library through `OidcClients.getClient("qits")` rather than by any class here (qits-1330). Off under
`%dev` and `%test`.

### What a boot does, in order

1. **`SharedResources`** makes the three shared volumes (`qits_shared_*`) and asks whether
   `qits-net` is there. **It never creates a network**: one invented here would be a network no
   other module's containers are on, and a bridge cannot be created on a swarm host at all.
2. **`BootSweep`** adopts what is still running, settles what stopped per policy, and replays a
   delete that never finished.
3. **`ContainerObserver`** starts its ticker — last, by CDI priority, so no observation pass meets
   an in-flight row before the sweep has decided about it.

None of the three fails a boot. A host that has just rebooted has this service up before its docker,
and an orchestrator that refused to start because it could not reach docker would be one that could
not be deployed to fix docker.

### The health probe

    GET /containers/q/health/ready     the gate; UP only when both stores are reachable
    GET /containers/q/health/live      the process is running

Readiness, not liveness: quarkus-agroal contributes a check per datasource, so a container that
booted and cannot reach its registry is red.
