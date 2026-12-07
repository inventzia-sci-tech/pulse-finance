# Initial transitioning notes

## Scope

This document records the transitioning of the **old Java finance infrastructure** in
`j_algotrading_infrastructure/Core/JavaCepFinance` (and the parts of `JavaCoreLib` it leans on) into
**pulse-finance**.

The old system is a CEP-style, event-driven trading infrastructure built on `A_Datum`,
`A_RunnableProducerConsumer` and `Topic`. Pulse provides the replacements for that substrate:
**pulse-data** for generated, schema-defined datum types, and **pulse-beacon** for the engine,
topics, actors, gateways, run recording and SQL persistence. What remains to be transitioned is the
*financial* content: position accounting, PnL, portfolio analytics, execution simulation and exchange
simulation.

This is not a lift-and-shift. Each old package is reviewed on its own terms, and the outcome per
package is one of:

- **close port**: the logic is the asset; carry it over with minimal change,
- **port the logic, replace the layer**: behaviour is the spec, the surrounding structure is not,
- **rewrite**: the old structure encodes assumptions that no longer hold,
- **drop**: superseded by pulse-data or pulse-beacon.

Reviews are added here package by package as they are done. The document began as pure analysis;
implementation has since started, and [Implementation status](#implementation-status) is the current
record of what exists versus what is still a decision. Normative specifications live beside it in
`docs/`.

### Conventions assumed

- Java namespace `com.inventzia.pulse.finance`, Python namespace `inventzia.pulse.finance`
  (see `README.md`).
- Datum types are **never** hand-written in this repo, but they **are owned** by it: finance YAML
  lives in `pulse-finance/schemas/`, and pulse-data's generators are invoked against it to emit
  bindings under the finance namespace plus a finance `DatumTypeProvider`. See
  [Decision: datum ownership](#decision-datum-ownership). This was the first decision the package
  review forced, and it was resolved against the initial proposal.
- Event-driven components extend `AbstractActor` (consume and publish) or `AbstractGateway`
  (drive the clock / own an external boundary) from `pulse-beacon-core`.
- Money is `BigDecimal`. There is no float anywhere in a monetary path.

---

## Decision: datum ownership

**Question.** Should finance datum types (`Position`, `PositionState`, and every finance event that
follows) be owned by the **pulse-data** repository as a new core schema group, or owned by
**pulse-finance** and generated with pulse-data's generators?

**Decision: pulse-finance owns its datums.** The initial proposal in the `position` review, a new
`position` schema group inside pulse-data, is withdrawn. It was wrong, and not merely stylistically:
it would bypass the extension mechanism that pulse-data was deliberately built to provide.

### The two decisions, kept separate

The question only looks like one decision. It is two, and conflating them is what made the original
proposal look reasonable:

| | Decision | Answer |
|---|---|---|
| **Meaning** | Who owns the *semantics and evolution* of orders, fills, positions and valuations? | **pulse-finance** |
| **Machinery** | Who provides generation, codecs, discovery and cross-language validation? | **pulse-data** |

Finance owning the meaning does not require finance to own the machinery, and using the machinery
does not require the meaning to move into it. The SPI exists precisely to let those two answers
differ.

**Using the extension mechanism does not push work onto application developers.** The provider is
implemented **once**, here in pulse-finance. An application installs the package and uses the types;
discovery is automatic in both languages (verified below). Packaging the provider (the Python
entry point and the Java `META-INF/services` entry) is pulse-finance's responsibility, discharged
once, not an obligation inherited by every consumer.

### Ownership across the stack

| Package | Owns |
|---|---|
| `pulse-data` | Datum contract, schema tooling, codecs, registry, and broadly shared types |
| `pulse-finance` | Financial schemas, generated bindings, accounting and simulation |
| Broker adapters | Broker-specific types, and their conversion to the shared finance types |

Every financial application and adapter reuses the **same** finance datums, so finance ownership does
not fragment the vocabulary: a broker adapter converts *into* these types rather than defining
rivals to them.

**`CdfBar`.** It currently lives in pulse-data and is a precedent, but it does not determine where
subsequent financial types live. Leave it in pulse-data for compatibility through this transition,
and **do not duplicate it** in pulse-finance. If it is ever re-homed, that is a separate, deliberate
migration, not something this decision triggers.

### Why this path is designed, implemented and already exercised

1. **The SPI exists and is namespace-enforcing.**
   `com.inventzia.pulse.data.datum.DatumTypeProvider` declares `providerId()` as a *"reverse-DNS
   namespace root; every contributed `TYPE_ID` starts with it + `.`"*, alongside `spiVersion()`,
   `packageVersion()`, `bindings()` and a `manifest()` hook. `DatumTypeRegistry` discovers extension
   providers via `ServiceLoader` (core is seeded directly, never discovered), and **validates** the
   namespace rather than trusting it:

   ```java
   if (!b.typeId().startsWith(pid + ".")) {          // DatumTypeRegistry:232
       fail(... "' is not under its namespace '" + pid + ".'");
   }
   ```

   It also rejects an empty/malformed `providerId` and duplicate provider IDs. So a cross-repository
   `TYPE_ID` collision (the one real argument for central ownership) is **detected and rejected at
   startup**, by validation, rather than left to a convention someone must remember. Stated
   precisely: nothing stops two repositories *authoring* conflicting declarations; what the registry
   guarantees is that such a pair cannot start ambiguously: it fails, naming the offender.

2. **The generators are fully parameterised for out-of-repo use.** Both `generate_java.py` and
   `generate_python.py` take `--schemas-dir`, `--output-dir`, `--base-package`, `--provider-id`,
   `--provider-class` and `--package-version`. The defaults are core's values; nothing about them is
   core-only. The provider class itself is generated (`CoreDatumTypeProvider.java` carries
   *"THIS FILE IS GENERATED. DO NOT EDIT MANUALLY."*), so an extension gets its provider for free.

3. **There is a complete working precedent, in both languages, with tests.**
   `pulse-beacon/examples/pulse-ext-example/` owns `schemas/extended_bar.yaml` and generates
   `ExtendedBar` + `ExtDatumTypeProvider` (`providerId() == "com.inventzia.pulse.ext"`) into
   `com.inventzia.pulse.ext.schemas` and `inventzia.pulse.ext.schemas`, registered through
   `META-INF/services/com.inventzia.pulse.data.datum.DatumTypeProvider`, driven by a 25-line
   `regen.sh`, and covered by `tests/test_datum_registry_spi.py` and
   `tests/test_type_universe_gate.py`. pulse-finance is the same shape as that example, one size up.

**What this buys.** Finance schema releases decouple from core pulse-data releases, the point that
matters most, since finance schemas will churn (instrument model, multiplier, fee and cash-flow
events) while core should not. Codecs, schema fingerprints, the tagged `DatumCodec`, cross-language
parity and registry validation are all preserved, because they are properties of the generator and
the SPI, not of the repository the YAML sits in. Nothing finance-specific enters core's type
universe, so a non-finance deployment stays unaware of it.

**What the alternative would have cost.** Putting the types in pulse-data saves the initial
packaging work, a one-off. The standing cost is that every change to a financial contract becomes a
change to the foundational package: its release cadence, its compatibility decisions, and its default
type universe. Non-financial users would inherit that coupling even if they never instantiate a
position. A one-time packaging cost in exchange for permanent decoupling of the layer that will churn
most is the right trade.

**What this decision does cost, stated honestly.**

- **A build-time dependency on pulse-data's generators**, not just its artifacts. The ext example
  resolves them by sibling-checkout path with a `PULSE_DATA_GENERATORS` override; pulse-finance needs
  the same, and `regen.sh` output must be committed so a consumer building from source does not need
  Python.
- **Two separate guarantees must both be pinned.** `SPI_VERSION` compatibility (currently `1`) is a
  *runtime* contract between the finance provider and pulse-data's registry. **Generator
  reproducibility is a different guarantee**, and a sibling checkout plus `SPI_VERSION == 1` does not
  provide it: the same schema run through two generator revisions can emit different bindings while
  both remain SPI-1 compatible. Record the **supported generator version or revision** explicitly
  (pinned in `regen.sh` and stated in the README), and have **CI regenerate and fail on any
  difference** against the committed output. Pinning one and assuming the other is the trap.
- **SQL support is per-field, not automatic.** `StorageMapping` maps scalars and refuses what it
  cannot represent exactly: arrays are rejected outright today. "A SQL table for free" was an
  overstatement in the original review; the correct claim is that *mappable* finance schemas get a
  table for free, and a schema must be checked against `StorageMapping` before it is relied on for
  persistence or recovery.

### Acceptance test for this decision

**A finance application must be able to use these types through ordinary installation and startup,
with no manual registry manipulation.** If that experience is cumbersome, the fix is to improve
extension packaging once, which benefits every future domain package, not to move the schemas into
core.

**Status: MET.** `pytest tests/` passes in release mode (`PULSE_FINANCE_RELEASE=1`), 26 tests,
with the four placeholders replaced by real scenarios. The evidence:

- **Four wheels built and installed offline** (`--no-index`) into a venv **outside the checkout**:
  pulse-data, pulse-beacon, pulse-finance and a second extension. Asserted non-editable, and that
  every distribution resolves from inside the venv rather than the source tree.
- **`start_jvm()` with no arguments** composes three jars, and the Python and Java provider lists
  are asserted **identical**, which is the cross-language gate passing on installed artifacts.
- **Composition is proven, not asserted**: a second extension under a third-party namespace
  (`com.acme.telemetry`, generated by pulse-data's generators with no `inventzia` prefix anywhere)
  is installed alongside finance, and both providers and both type sets are used.
- **Exact decimals across both crossings**: `68.47` and `0.000000000001` survive Python to Java to
  Python unchanged.
- **Engine delivery, not only serialisation.** A Python source gateway publishes `Position`
  datums, the Java engine and time machine order and route them, and a Python actor receives all
  three in event-time order with exact decimals. The codec round trip alone bypassed gateways,
  routing and dispatch.
- **The build guards run where a jar exists.** They stage on demand and, under
  `PULSE_FINANCE_RELEASE=1`, **fail** rather than skip when Maven or a JDK is missing. Run bare in
  the release job they had reported nine skips and exit code zero, which is indistinguishable from
  nine passes.
- **Mutation-tested**, repeatedly, because a green acceptance suite that cannot fail is worthless:
  removing the second extension's `jvm_classpath` declaration breaks three scenarios; reverting
  the `execution` extra to bare pulse-beacon breaks six; making the contributor return an empty
  list instead of raising breaks five; and silencing the recording actor breaks engine delivery.

**Still outstanding**, deliberately: a *Java actor* deriving and republishing a finance datum. That
needs a Java actor class inside finance's jar, and finance has no compile-time pulse-beacon
dependency yet. It arrives with `PositionManagerActor`.

What this does **not** prove, and must not be read as proving: that a user can obtain the required
pulse-beacon from a package index. Development and CI build beacon's wheel from a pinned commit.
Publishing finance still requires a published pulse-beacon containing discovery, tested through the
`execution` extra's declared dependency.

The original gap, recorded for the history:

What the ext example does establish:

- **Python discovery** is PEP 621 packaging metadata:
  `[project.entry-points."inventzia.pulse.datum_types"]` in `pyproject.toml`, read by
  `importlib.metadata.entry_points(group=…)` in pulse-data's `registry.py`.
- **Java discovery** is `ServiceLoader` over
  `META-INF/services/com.inventzia.pulse.data.datum.DatumTypeProvider`.
- **Application code touches the registry zero times.** Both ext examples call only
  `registerPublisher` / `registerActor`; `AbstractEngine.initialize()` runs SPI discovery itself, and
  `DatumTypeRegistry.of(…)` is documented as being for tests and custom universes.
- **Cross-language divergence is caught and named.** `pulse-beacon/tests/test_type_universe_gate.py`
  asserts a provider present on one side only is detected and reported by type name (*"only in
  Python"*) rather than failing silently later.

What it does **not** establish, and this is the gap:

```python
# pulse-ext-example/examples/extended_bar_run.py:32,101
_EXT_JAR = Path(__file__).resolve().parents[1] / "java" / "target" / "pulse-ext-example-0.1.0.jar"
...
raise FileNotFoundError(f"build the extension jar first: {_EXT_JAR} (mvn -f java/pom.xml package)")
...
jpype_host.start_jvm(extra_classpath=[_EXT_JAR])
```

The example locates its Java JAR by **hardcoded path into its own source checkout's Maven build
output** and injects it with `extra_classpath`. It therefore proves discovery works *given a
classpath the developer assembled by hand*; it proves nothing about the installed-wheel experience,
which is precisely what the criterion is about. An earlier draft of this section claimed the
criterion was "already satisfied"; that was too strong and is withdrawn.

**Finance must still specify** how its installed wheel ships or locates the Java JAR, and how startup
puts it on the classpath without the application knowing a path. Candidate approaches (to be decided
during provider packaging): ship the JAR inside the wheel as package data and have the finance
package contribute it to the classpath automatically; or publish a classpath-contribution entry point
that `jpype_host` consults, so no caller passes `extra_classpath` at all. The second is the better
outcome and would benefit every future domain package; see the note on fixing packaging once.

**The real acceptance test, to be written and gated in CI:**

1. Build the distributions (wheel + JAR) as a release would.
2. Install them into a **clean environment, outside the source checkout**, with no Maven available
   and no manually located JARs.
3. Run a **Python → Java → Python finance-event round trip**: publish a finance datum from Python,
   have a Java actor observe it, return a derived finance datum to Python, asserting the values
   survive both crossings.
4. Assert the application code contains no `extra_classpath`, no path into a `target/` directory, and
   no registry manipulation.

Until that test exists and passes, the installation criterion is **open**. If it turns out cumbersome,
the fix is to improve extension packaging once, in pulse-data / `jpype_host`, not to move the schemas
into core.

### Proposed design for the installation criterion

**Status: proposed, not implemented. One of the changes lands in pulse-beacon, so it is not
pulse-finance's decision alone.**

#### What already exists

`jpype_host.resolve_classpath()` resolves beacon's classpath three ways, in order: an explicit
`jars_dir`; else a **shaded runtime jar bundled in the installed wheel**
(`inventzia.pulse.beacon._runtime/pulse-beacon-runtime.jar`, located via `importlib.resources`,
staged by `build-runtime-jar.sh`); else staged jars in a source checkout. Beacon has therefore
already solved this for itself. What it has no path for is **anyone else's** jar, which is why
`pulse-ext-example` falls back to `extra_classpath` and why the criterion is still open.

#### The entry-point contract

| | |
|---|---|
| **Group** | `inventzia.pulse.jvm_classpath` |
| **Each entry point references** | a **callable**, not a module attribute, returning a sequence of JAR paths |
| **The callable must not** | start a JVM, import JPype, or touch the datum registry. It runs *before* Java exists, so it may only locate resources (`importlib.resources`, package data) |
| **The callable may** | return an empty sequence, which is not an error: a data-only install legitimately contributes no jar |

A callable rather than a static path lets a package locate its own resources through
`importlib.resources`, which is the only portable way to do it from inside a wheel, including a
zipped one.

**Beacon's obligations**, all discharged **before** the JVM starts:

1. **Deterministic order.** Contributions are collected in a defined order, sorted by entry-point
   name, so a classpath is reproducible across machines and installs. Entry-point iteration order is
   otherwise unspecified, and an unstable classpath makes version-shadowing bugs irreproducible.
2. **Normalise and deduplicate.** Absolute, OS-normalised paths, the way `_normalize_classpath_entry`
   already does, so the same jar contributed twice appears once.
3. **Validate and attribute.** A contributor that raises, or that returns a path which does not
   exist, fails startup with a message **naming the distribution responsible**. A missing jar
   discovered as a `NoClassDefFoundError` deep in a run is the outcome this exists to prevent.
4. **Report the composition.** The source description that `resolve_classpath` already returns names
   the contributing packages, so a wrong classpath is diagnosable from the log alone.

**Interaction with the existing inputs.** Contributions are included in **every** startup mode, so
behaviour does not change depending on which argument a caller happened to pass. Resolution order
becomes: beacon's own jars (explicit `jars_dir`, else bundled, else staged), then discovered
contributions, then `extra_classpath`. The explicit argument stays last so a developer can still
override, and `jars_dir` continues to replace only *beacon's* jars rather than suppressing
contributions.

#### The already-running JVM path needs the same treatment

Adding discovery to `resolve_classpath()` alone is **not sufficient**, and this is the part most
likely to be missed. `start_jvm()` takes a separate branch when a JVM is already running, and its
classpath check is guarded:

```python
if jpype.isJVMStarted():
    if jars_dir is not None or extra_classpath:      # <- only then is anything checked
        ...
```

So a **no-argument** `start_jvm()` against a running JVM resolves no classpath and checks nothing.
Since the recommendation above makes the no-argument call the normal one, that hole becomes the
common case rather than an edge case. It matters for notebooks, for retries after a failed
verification, and for host applications that booted the JVM before calling beacon.

**Required behaviour on reuse:** resolve the discovered contributions, compare them against the
running classpath, and if any are absent raise with a clear instruction to restart the JVM with the
full classpath. Cross-language verification (`verify_type_universe()`) must continue to run on
reuse, as it does today.

#### Why a thin jar, stated correctly

An earlier draft of this section claimed that duplicate classes in two jars would produce two
incompatible `DatumTypeProvider` types and a `ServiceConfigurationError: not a subtype`. **That was
wrong.** Java type identity is the pair of the class and its *defining class loader*, so two copies
of a class on one ordinary flat classpath do not yield two types: the first copy found wins and the
second is simply never loaded.

The real reasons for a thin jar are sufficient on their own:

- **Version shadowing.** Beacon's bundled jar already embeds pulse-data, Jackson and jspecify
  (measured: 2,213 entries, of which pulse-data 22, Jackson 1,185, jspecify 6). A second copy at a
  different version would be shadowed silently by whichever appears first, which is a bug that
  reproduces only on some orderings.
- **Duplicate dependencies.** Shading the same libraries twice inflates the artifact and the
  install for no benefit, since beacon's jar is always on the classpath ahead of the contributions.
- **Unpredictable linkage.** Which copy satisfies a given reference depends on classpath order, and
  that is not a property a release should depend on.

A thin finance jar is also *sufficient*, precisely because beacon's fat jar supplies pulse-data and
Jackson already.

Related detail worth recording: beacon's jar carries **no**
`META-INF/services/com.inventzia.pulse.data.datum.DatumTypeProvider` entry, consistent with core
being seeded directly rather than discovered. Finance's services entry therefore remains the only
one, and the namespace check still applies to it.

#### Why not a bootstrap per package

The alternative is for finance to provide its own bootstrap calling
`start_jvm(extra_classpath=[its own jar])`. It does not compose. **Under beacon's supported startup
contract** the classpath is fixed at `startJVM` and not extended afterwards, which `start_jvm`
enforces by raising rather than silently dropping late additions. (This is beacon's contract, not a
universal claim about the JVM: a program can always load classes later through its own class loader.
Beacon does not, and application code should not have to.)

So with one bootstrap per package, finance and a broker adapter become mutually exclusive: whichever
starts the JVM first wins, and the other package's types cannot be loaded. Broker adapters are named
in the ownership model above, so this is not hypothetical.

There is also a symmetry argument. Type discovery is **already** an entry point
(`inventzia.pulse.datum_types`). Without the matching mechanism for jars, the Python side can
discover a provider whose Java classes the JVM cannot load, and the cross-language type-universe
gate reports that as a mismatch without explaining the cause.

#### Artifact construction and dependency versions

- **The wheel must contain the freshly built jar**, together with its
  `META-INF/services` resource, and not a stale staged artifact. Beacon already guards this: its
  build backend fails a release wheel when the runtime jar is missing. Finance needs the equivalent,
  and the jar's build must be part of producing the wheel rather than a step someone remembers.
- **Maven belongs to the build environment only.** The jar is built with Maven where the wheel is
  produced; installation and execution are then tested in an environment with **no Maven at all**.
- **Finance declares compatibility with the beacon release that provides discovery.** Until that
  release exists, finance cannot depend on it, which is why change 1 below gates the rest.
- **Keep data-only use lightweight.** If using finance's types from Python without running a JVM
  should stay dependency-light, the beacon dependency belongs in an optional extra (an execution
  extra) rather than the base requirements.
- **Thin means finance classes and resources only.** Any future Java dependency of finance that
  beacon's jar does not already supply needs its own declared packaging treatment, decided then, not
  absorbed silently into the jar.

#### The three changes

| # | Repository | Change |
|---|---|---|
| 1 | **pulse-beacon** | The entry-point contract above: discovery in `resolve_classpath()`, deterministic order, normalisation and deduplication, attributed validation before the JVM starts, **and the equivalent check on the already-running path**. Additive and backward compatible, but it needs a release. |
| 2 | **pulse-finance** | Freshly built jar staged into `inventzia/pulse/finance/_runtime/`, declared as `package-data`, with a build-time guard against a missing or stale jar, plus the entry point. Mirrors beacon's `_runtime` pattern without the shading. |
| 3 | **pulse-finance** | The acceptance tests below, replacing the release-gated placeholders in `tests/test_installation.py`. |

#### Acceptance tests

The round trip alone does not test the thing the design exists for, which is **composition**. Each
JVM scenario runs in its **own process**, because a JVM cannot be started twice in one interpreter
and reusing one would make the scenarios interfere.

| Scenario | Asserts |
|---|---|
| **Finance alone** | wheel and jar installed into a venv **outside** the checkout, no Maven present; a Python to Java to Python finance-event round trip preserving exact decimal values; application code contains no `extra_classpath` and no path into a `target/` directory |
| **Finance plus a second extension** | both installed, plain `start_jvm()` with no arguments, **both** providers present in the registry and both type sets usable. This is the justification for the whole design, so it is a test and not a remark |
| **Repeated startup** | `start_jvm()` twice in one process is idempotent and still verifies the type universe on reuse |
| **Already-running JVM missing a contribution** | a JVM started without a contributed jar fails with an attributed, actionable restart instruction rather than a `NoClassDefFoundError` later |
| **Missing packaged jar** | a package whose jar is absent fails at startup, naming the distribution |

#### Build-time guard: existence is not enough

pulse-beacon's `_build_backend.py` is the precedent but only the starting point: it checks
`_RUNTIME_JAR.is_file()` and nothing more. A jar that exists but was built from older sources
passes it. Finance's guard must additionally establish that the jar is **current** and **complete**:

- **Freshness by digest, not timestamp.** Record a digest of the build inputs (the Java sources and
  the generated bindings) alongside the staged jar, and fail the wheel build when it does not match.
  File modification times are unreliable here: a checkout, a copy or a clock skew can make a stale
  jar look new, and WSL and Windows disagree about them.
- **Content verification.** Open the staged jar and assert it actually contains the provider class
  and its `META-INF/services/com.inventzia.pulse.data.datum.DatumTypeProvider` entry. A jar built
  from a broken Maven profile can be present, correctly dated, and still contribute nothing, which
  surfaces as a type-universe mismatch rather than a packaging error.
- **Thin.** Finance classes and resources only. Beacon's shaded jar already supplies pulse-data and
  Jackson, and duplicating them invites version shadowing (see above).

#### Acceptance must run against installed wheels

Not editable installs, and not the Maven-output fallback. The scenarios are only evidence if the
artifact under test is the artifact a user would receive:

| Scenario | Requirements beyond "it runs" |
|---|---|
| Finance alone | wheel + jar installed into a clean environment **outside** the checkout, no Maven present, no editable install. Assert the **provider identity** (`providerId`, package version) and **exact decimal values** across the Python to Java to Python round trip, not merely that startup succeeded |
| Finance plus a second extension | the second extension must also arrive **as a wheel containing its own jar**. Plain `start_jvm()`, then assert **both** provider identities are present and both type sets usable |
| Repeated startup | **two `start_jvm()` calls in the same process**, isolated from the other scenarios, asserting idempotence and that verification still runs on reuse |
| Already-running JVM missing a contribution | an attributed, actionable restart instruction naming the package, not a later `NoClassDefFoundError` |
| Missing packaged jar | **both** halves: the wheel build is **rejected** when the jar is absent, and an installed-but-damaged artifact fails at **startup** with an actionable message |

#### Dependency pinning: a commit for development, a published version for release

`0.4.0-SNAPSHOT` is a Maven development coordinate. It is neither an immutable pin nor a Python
dependency floor, so it cannot serve either purpose:

- **Development and CI pin a pushed pulse-beacon commit** that contains discovery, and build its
  wheel for the acceptance tests. As of this writing `9a89256` on `origin/main` qualifies: the
  discovery commit `1f942ae` is reachable from it.
- **Ordinary installation stays lightweight.** `pulse-finance` requires only `pulse-data`; the
  pulse-beacon requirement belongs in an **execution extra**, so using the finance types from Python
  without running an engine pulls in no JVM bridge.
- **Before publishing**, require a **published** pulse-beacon version containing discovery and test
  installation through that declared dependency.

Worth stating plainly, because it is easy to conflate: passing the five scenarios resolves the four
installation placeholders and the release gate, but it does **not** prove that a user can obtain the
required pulse-beacon from the package index. That is a separate, later criterion.

#### Consequences

Change 1 is cross-repository and needs a pulse-beacon release before pulse-finance can depend on it,
so it is wider in scope than the rest of this work. It is the "improve extension packaging once"
case: every future domain package gets the same behaviour for free.

The fallback, if the blast radius must stay inside pulse-finance, is the bootstrap-per-package
option. It would pass the Finance-alone test today and fail the composition test by construction.

### Generator defects found for out-of-repo ownership

Three small pulse-data bugs, all invisible while core was the only consumer. Each is an
"improve extension packaging once" fix that benefits every future domain package:

1. **The licence/provenance header is hardcoded to pulse-data.** `generate_python.py` and
   `generate_java.py` emit *"This file is part of pulse-data."* into every generated file, with no
   `--project-name` to override it. Confirmed against the ext example's committed output:
   `src/inventzia/pulse/ext/schemas/extended_bar.py` and `ExtendedBar.java` both carry it. So
   pulse-finance's generated bindings would misattribute their own ownership, in the files whose
   ownership this decision is about. Needs a project-name/licence-header argument.
2. **`--package-version` has a silently wrong fallback.** Omitted, `generate_python.py` calls
   `_project_version()`, which reads `pyproject.toml` from `_PROJECT_ROOT`: *pulse-data's* root, not
   the target package's. An extension that forgets the flag gets a provider reporting pulse-data's
   version as its own `packageVersion()`, with no warning. It should resolve the version relative to
   `--output-dir`, or refuse to guess. `regen.sh` here passes it explicitly and says why.

3. **A field description ending in a double quote generates unparseable Python.**
   `generate_python.py:208` takes a description with `.strip().rstrip(".")` and line 266 emits it
   as `"""{desc}"""`, so a trailing quote, even one behind a full stop, yields four quotes in a
   row and the module is a syntax error. Found by writing `orderflow/execution.yaml`, whose
   `venueExecutionId` description ended on a quoted phrase from the old code's own comment.

   The failure mode is the problem as much as the bug. `regen.sh` printed `2 generated` and exited
   0; `regen.sh --check` passed, because it diffs committed output against freshly generated output
   and both were broken identically; the Java suite was entirely unaffected, since javadoc has no
   such rule; and the only thing that failed was an installed-wheel acceptance test, three minutes
   into the slow suite, reporting a `SyntaxError` raised inside a subprocess. The generator should
   escape or reject such a description rather than emit invalid source.

   Guarded locally in the meantime by `tests/test_generated_bindings.py`: one test imports every
   generated module, found by walking files rather than `pkgutil`, which does not descend into a
   namespace subpackage like `schemas/orderflow/` and so would have missed the broken module; and
   one lints the schemas for the exact condition, naming the offending field.

None of the three blocks the decision; all should be fixed before the first finance release so the
generated artifacts are correctly attributed and cannot be silently invalid.

**Mechanics to implement.**

```
pulse-finance
  schemas/                                  <- finance YAML, owned here
    position.yaml
    position_state.yaml
  regen.sh                                  <- modelled on pulse-ext-example/regen.sh
      --provider-id    com.inventzia.pulse.finance
      --provider-class FinanceDatumTypeProvider
      --base-package   com.inventzia.pulse.finance.schemas   (java)
      --base-package   inventzia.pulse.finance.schemas       (python)
  core/java/src/main/resources/META-INF/services/
      com.inventzia.pulse.data.datum.DatumTypeProvider
      → com.inventzia.pulse.finance.schemas.FinanceDatumTypeProvider
```

Every finance `TYPE_ID` is therefore `com.inventzia.pulse.finance.*`, enforced by the registry.

**Consequence for pulse-data: none required.** No finance schema group, no core change. The one
pulse-data item the review surfaced stands on its own merits: enum constraints are unsupported by
the manifest normaliser and the generators, which is an implementation dependency for
`PositionPoint` regardless of which repository owns the schema.

---

## Decisions governing implementation

**This section takes precedence.** Everything below it (the `position` package review and its
inline `comment:` annotations) is retained as the *analysis record*: how the conclusions were
reached, what was measured, and which initial proposals were wrong. Where a statement in the review
conflicts with this section, **this section governs**. An implementer needs to read only this section
plus [Decision: datum ownership](#decision-datum-ownership) to know what is binding.

### Settled

| # | Decision |
|---|---|
| S1 | **pulse-finance owns its finance schemas**, generated with pulse-data's generators under `com.inventzia.pulse.finance.*`. pulse-data owns the machinery. See the datum-ownership decision. |
| S2 | **No binary floating point in any monetary or quantity path**, in any signature, including constructors, clones and accessors. `Money`'s float round-tripping is the measured reason the old types cannot be ported as-is. |
| S3 | **`PosPnLTracker`'s trade-case decomposition is the asset** (open / add / reduce / close / reversal) and is preserved in structure, but validated against independently calculated fixtures, never against legacy output. |
| S4 | **`MonoStrategyPositionManager` is rewritten**, not ported: typed per-topic handlers on an `AbstractActor`, immutable validated configuration, no `System.exit`. |
| S5 | **Package split** `…finance.position` (accounting) and `…finance.portfolio` (analytics), dependency `portfolio → position` only; one `core/java` module to begin with. |
| S6 | **Essential-actor failure propagation is a prerequisite**, not an existing guarantee: `AbstractEngine.dispatchToActor` isolated actor exceptions and continued. **Met in pulse-beacon `867b438`** (2026-11-26): an actor registered `ActorFailurePolicy.ESSENTIAL` fails the run when it throws or calls `failTerminally`. |

### Open: must be decided before schemas or recovery are committed

These are decisions, not topics. Each may be **deliberately narrow for the first release**; a
universal accounting model is not a precondition for starting. What is a precondition is that each
has a written answer, because each one reaches into both the schemas and the arithmetic kernel.

| # | Decision | Why it blocks |
|---|---|---|
| ~~D1~~ | **DECIDED.** `InstrumentSpec` beside the events; quantity scale honoured by the kernel but capped at what the wire format carries; currency on the spec alone, enforced. No spec version in v1, which leaves D4's versioning item unmet by design. See `docs/spec-accounting-decisions.md`. | Settled and implemented. |
| ~~D2~~ | **DECIDED.** Exact addition; division at scale 12 `HALF_EVEN`; persisted 12. Money stays a bare decimal with currency on the spec. Presentation and settlement rounding are explicitly out of scope for v1, and the `DECIMAL(38,12)` ceiling is recorded rather than enforced. | Settled and implemented. |
| ~~D3~~ | **DECIDED.** `realized + (unrealized - openingUnrealized) + income - withholding - fees - basis adjustments`, checked at runtime after every mutation (the residual is mark-independent). Income and withholding were added once paid cash distributions were implemented. A ratio split needs no adjustment term. See `docs/spec-accounting-decisions.md`. | Settled and implemented. |
| D4 | **PARTLY DECIDED.** D4a: one mandatory event id across all four inputs, one shared set, accounting identity on the checkpoint. D4c: the checkpoint is a plain JSON **file**, one per manager, temp-then-rename, not SQL and not a datum. The boundary is an offset into an append-only journal of every position-affecting event, fills and corporate actions alike, not a timestamp. D4b (the journal's write order and identity, and coherent capture of state with position) and D4d (bounding retention, where v1 keeps every id) remain open, as does the untracked/blacklist lifecycle. | D4b blocks recovery correctness. |
| D5 | **Strategy contract**: do strategies read manager state synchronously, or react to published position-update events? | Actor priority (which exists) orders *invocation*, not delivery of derived events; the two contracts need different tests. |

### Superseded statements in the review below

Retained for the record, but **not** to be implemented as written:

- *"Position and PositionState become generated pulse-data schemas"* → superseded by S1.
- *"it earns the SQL gateway for free"* → overstated. `StorageMapping` maps scalars and refuses what
  it cannot represent exactly; mappability is per-schema and must be checked.
- *"Add the `pnl1`/`pnl2` assertion"* → superseded by D3.
- *"pulse-beacon has no actor-priority equivalent"* → false; `MultiClientEngine.registerActor(…,
  highPriority)` exists. Corrected inline.
- *"The port should round only at presentation"* → insufficient, superseded by D2.
- *"routed through pulse-beacon's failure channel"* → that channel covers gateways; see S6.
- *"`TYPE_ID` collision is structurally impossible"* → corrected to *detected and rejected at
  startup*.
- *"installation criterion already satisfied"* → withdrawn; the criterion is open pending the
  clean-environment round-trip test.

### Implementation status

Status refreshed on **2026-12-04**, with corrections by replay with exclusion added. Local
verification: **351 Java tests** and **55 Python tests** green, installed-package acceptance included,
and the recorded scenario passes all 49 of its checks across two chained runs. It now runs from a
run configuration file (`src/test/resources/PositionManagerActorEngineRun.yaml`) that compresses a
day's valuation points into its 99-second window, SOD, two IDY and EOD, and saves `config.yaml`. Remote CI was first
observed green on 2026-11-26.

| Item | State |
|---|---|
| Package skeleton | **Done.** `core/java/pom.xml` (`pulse-finance-core` 0.1.0-SNAPSHOT, **release 17** matching pulse-data and pulse-beacon), `position`/`portfolio` packages, Python namespace. |
| Provider packaging | **Done, and the installation criterion is met.** `regen.sh` (+ `--check`), one authoritative pin in `generator.pin`, Python entry point and Java `META-INF/services` both enabled. Discovery is proven from installed wheels in a clean environment outside the checkout, with a second extension also installed from a wheel: both providers load under a plain `start_jvm()`, exact decimals survive a tagged-JSON round trip, and delivery through the engine is asserted rather than inferred from the codecs. The Java half travels through the generic `inventzia.pulse.jvm_classpath` group in pulse-beacon, so no application touches a classpath. |
| First schemas | **Two done.** `Position` v1 (since removed, see below) and `orderflow/Execution` v1, each confirmed field-by-field with the original author. Generated in both languages, `TYPE_ID` namespace-valid, every field exactly `StorageMapping`-representable. |
| Shared accounting fixtures | **Done.** `tests/fixtures/position_accounting.json`: repository level, consumed by both test suites, **13 cases / 25 asserted steps**, including a recurring VWAP and a multiplied contract (CL at 1000). Each case also runs as a dynamic test in `PositionTrackerFixtureTest`. |
| Pure accounting kernel | **Implemented and green; domain-contract confirmation still open.** `PositionTracker`, `InstrumentSpec`, `PositionSnapshot`, `TradeOutcome`, `Side`: no Beacon, no persistence, no clock, importing only `java.math` and `java.util`. **56 tests pass** across `PositionTrackerFixtureTest` (26, of which 13 are the fixture cases), `ReconciliationTest` (10), `EventDeduplicationTest` (8), `InstrumentSpecTest` (7) and `FinanceDatumTypeProviderTest` (5). D2's numerical policy is implemented (scale 12 `HALF_EVEN`); realized and unrealized PnL both come from the signed notional rather than a divided VWAP; an event id is mandatory on every mutating input with one shared set (D4a); and the reconciliation identity is asserted after every mutation. Every significant guard is mutation-tested. |
| CI | **Done.** `contracts`, `generator-pin`, `maven`, `installation`, and a tag-gated `release` job that sets `PULSE_FINANCE_RELEASE=1`. The build-guard tests run in `installation`, so a skip cannot pass for a result; the wheel-build backend refuses a jar that is missing, stale against an inputs digest, or present but without the provider registered in its content. |
| `PositionState` schema | **Written and tested.** `schemas/position_state.yaml`, 24 fields under F1-view/F2-B/F3-drop/F4-nullable. Booked facts required; mark, `markTime` and every derived figure nullable behind `valuationStatus`, which is the "unavailable is not zero" representation the spec called for. |
| `Execution` datum | **Written and tested.** `schemas/orderflow/execution.yaml`, 21 fields, the first grouped schema. `AccountingIdentity` supplies the one canonical encoding of the D4a triple, used as both routing key and checkpoint key, with its collision-freedom mutation-tested. Still needs the adapter that turns one into a kernel call. |
| `Cost` datum | **Written and tested.** `schemas/orderflow/cost.yaml`, 13 fields, sharing Execution's common block so a charge and a fill reach the same tracker. Defined as mapping to exactly one entry point, `applyFeeInCurrency`, so routing never depends on parsing `explanation`. Tests pin both that definition and what the kernel refuses today. |
| `EventVoid` datum | **Written and tested, deliberately not applicable yet.** `schemas/common/event_void.yaml`, 12 fields, one type for fills, costs and corporate actions because replay with exclusion works by event id regardless of type. A test shows what the obvious shortcut produces instead: an opposite-side trade leaves notional 550 and realized -50 where never having booked the fill leaves 600 and 0, with both sets of books internally consistent. |
| Recovery review: six correctness gaps closed | **All six reproduced first, then fixed.** (1) **Replay diverged from live accounting**: the actor released held fills on instrument arrival while a restore released only after the whole journal had replayed, so a held buy / instrument / sell / buy sequence gave +50 realised PnL live and -50 restored with identical final quantities. Releases moved into `accept(Instrument)`, which returns what it released; the trailing `retryAll` is gone from `restore`. (2) **Incidents were not journalled**: a blank id returned before the append and a conflict skipped it, so two incidents live became zero restored. The append moved to the top of `preCheck` and now happens on **every** offer, which also means an operator retry's application point is journalled, since a retry is an offer. (3) **A split kept the pre-split mark** and announced 1,000 of invented profit as `AVAILABLE`; valuation is now withdrawn until a post-split quote arrives, because there is no exact adjusted mark to compute. (4) **A torn tail was skipped but not repaired**, so the next append turned it into mid-journal corruption and a second recovery failed; the journal now truncates to the last complete record on open, and distinguishes an interrupted write (no trailing separator, dropped) from a complete record that will not decode (corruption, refuses to open). (5) **Pending publications were stored and never read back**; `restore` now reads them, and `unannouncedUpdates()` plus `adoptRecoveredPublications()` cover the bookings replay performed that no publisher saw. (6) **Publication could precede durability**: `book()` now forces the journal before returning an applied result, so nothing is announced that a host failure could lose. |
| Corporate actions: the whole-unit split | **Written and tested, narrowly.** `applySplit(preUnit, aftUnit, eventId)` in the kernel scales the quantity and leaves the notional alone, so the reported VWAP changes by exactly the inverse ratio and **no figure is rounded anywhere**: a direct payoff from D2's decision to hold signed notional rather than a per-unit price. The reconciliation identity does not move, and for a sharper reason than "nothing was earned": the residual is evaluated at a mark of zero, where position does not appear at all. A fractional result is **refused rather than truncated**, naming the missing cash-in-lieu input, where the legacy code truncated with a `(long)` cast. `schemas/orderflow/corp_action.yaml` carries the three corrective factors and the two identities. Everything else is held with a reason that names what it waits for: a cash effect (the booking policy is open, see below), a share addend (needs its own entry point, since adding 5 units to 7 is not a whole-unit ratio), a revision (needs replay with exclusion), an all-neutral action (more likely an adapter mapping error), and an action on an instrument we hold nothing in (a pre-ex-date fill can still arrive). |
| Income and withholding: paid cash distributions | **Decided and implemented.** The identity gained two terms, so it now reads `realized + (unrealized - openingUnrealized) + income - withholding - fees - basis adjustments`. A distribution is neither trading profit nor a contribution: as an external cash flow it would be excluded from performance and understate total return, as realised PnL it would be called trading profit. Withholding is accumulated separately from fees because a reclaim needs tax distinguishable from commission. Booked by **one atomic operation**, since income and withholding share one event id and two calls would have the second suppressed by the shared applied-id set, booking the gross and dropping the tax. Payment basis, signed income so a short is debited, three amounts required to agree exactly (`cashAddend == gross - withholding`), and nothing derived from the position held, since entitlement is fixed at the record date. Checkpoints read version 1 with both terms at zero, which is safe because terms that did not exist could not have been non-zero. **Each of the three amounts carries its own currency** rather than sharing one field: an adapter commonly reads the gross from one feed field and the tax from another, and one shared field cannot express a disagreement it therefore cannot detect. All three must be present whenever there is a cash effect, zero withholding included, so a forgotten field is distinguishable from a genuine zero; all three must agree with each other and with the instrument's settlement currency; and every check runs before any mutation. Found while implementing it: every currency comparison in the manager was case-insensitive, so `GBp` matched `GBP` and a fill or distribution quoted in pence would have been booked as pounds. A currency code is now refused unless it is three letters of one case, which admits a lower-case formatting slip and refuses the minor-unit convention, and the same rule now guards fills, costs, quotes and distributions. |
| **Deferred: receivables and payables** | A balance-sheet extension rather than a refinement. Recognising entitlement needs a receivable, and the kernel's only assets are cash and the position, so a receivable must enter `equity()` or net PnL is wrong between record date and payment. An unpaid obligation on a short is the same missing item. Standalone tax refunds and reclaims are deferred with them; the separate withholding accumulator is what keeps them addable without another identity change. Combined cash-and-share actions are held as unsupported. |
| Journal and manager checkpoint | **Written and tested together, with crash/restart equivalence proved.** `EventJournal` is append-only and written by the manager as a step of its own transition, not by a subscriber gateway: application order is not dispatch order, since a held fill is applied when its instrument arrives, so a gateway would record an order whose replay reconstructs a different computation from sound records at sound offsets. Write-ahead, so replay is re-offering through the ordinary `accept` overloads rather than a recovery-only branch. The journal carries a generated id, so an offset cannot be replayed against a different or recycled journal; a truncated final record is discarded, since it is an event nobody was told had been accepted. `ManagerCheckpoint` is one JSON file written temp-then-rename, carrying accounting, the full ledger, incidents, instrument provenance, marks, pending publications and the boundary. `checkpoint()` syncs the journal **first**, so no checkpoint can name a position beyond the durable one. Eleven tests, the central one asserting that a run interrupted mid-sequence reaches a state identical in every tracker field, event state, incident and mark to running straight through. Found while proving it: an accepted quote was never journalled, because a quote has no event id and so never reaches `preCheck`, which silently lost every mark taken after a checkpoint. |
| `PositionState` and quote-driven valuation | **Written and tested.** `schemas/position_state.yaml` (22 fields) under the agreed F1-view, F2-B, F3-drop, F4-nullable, plus `schemas/marketdata/quote.yaml`. Booked facts are required; the mark and everything derived from it are nullable with `valuationStatus` saying `AVAILABLE`, `NO_QUOTE` or `UNMARKABLE`, which is the "unavailable is not zero" distinction the legacy `Money` type could not make. The mark policy is the **mid, exact**: `(bid + ask) / 2` needs no rounding mode because 2 divides 10, and it is position-independent so one instrument has one mark. A one-sided market yields no mark rather than switching policy with liquidity. `accept(Quote)` reaches no tracker and cannot construct an applied `IngestionResult`, so a quote structurally cannot book. Deferred and named: staleness (needs a clock the manager deliberately lacks), side-dependent liquidation marking, and `UNMARKABLE`, which no input yet declares. |
| `Instrument` datum and the spec source | **Written and tested.** `schemas/reference/instrument.yaml`, 12 fields, the first schema in the reference family and so deliberately without the trade-message common block. Adds the multiplier the original lacked, which is the gap that computed a realized 60,000 as 1,558,500. `InstrumentCatalog` projects it to `InstrumentSpec`, answering D1's open question of where a spec comes from, and `KernelPurityTest` now enforces the kernel's JDK-only imports that four documents had merely asserted. |
| `Instrument` v2 and the universe instrument file | **Written and tested (2026-12-04).** Schema A of the universe work, decided field by field after surveying every instrument and universe representation in the original stack. `schemas/reference/instrument.yaml` is now **31 fields**: identity (listing `exchangeId` in the original codes, never a routing destination), economics (`contractMultiplier` x `priceUnitFactor` = the point value the kernel applies, so OJ is 15000 x 0.01 = 150 and pence stay GBP), official `tickSize`, `roundLot`, classification, and the terms of `FUT`, `OPT` (on a stock or on a future: `rootSymbol` is the family, `underlyingId` always an instrument), `BOND` (counted in bonds, clean prices; accrual deferred), `CASH` and `CRYPTO`. `externalId` removed (alternate identifiers become their own records, schema B). `InstrumentRules` checks each type's required terms, refuses another type's terms, and checks the id convention (`CL_202409`, `AAPL_20240920_C_200`, `EURUSD`). `InstrumentCsv` reads `instruments.csv` strictly: header names fields exactly, every cell parsed by its field's type, exponents/grouping/reformatted dates refused, unique ids, underlyings in the universe, every problem reported with line and field. `InstrumentMigration` upgrades a stored v1 instrument on journal and checkpoint read (`multiplier` -> `contractMultiplier`, factor 1), so existing runs still resume. Samples in `tests/fixtures/universe/instruments.csv` (13 rows, every type). **Not yet:** crypto's fractional quantities (D1 reopened as a separate step). |
| `InstrumentIdentifier` (schema B) | **Written and tested (2026-12-05).** The original's pseudonym map (`identifierTypeToIdentifier`, and `Universe`'s per-pseudonym bijective maps) flattened to one record per (instrument, scheme): `identifierKey` = `instrumentId|scheme`, checked against its fields like `accountingKey`; `scheme` is the pseudonym, an open upper-case code (EXCHANGE, IB_CONID, IB_LOCAL_SYMBOL, KIBOT, YAHOO, ISIN, CUSIP, SEDOL, FIGI, RIC, BBG_TICKER). Unique both ways within a scheme, which the original checked against the wrong map; so a shared broker root such as IB's `CL` is refused here and belongs to the broker mapping (E). `IdentifierCsv` reads `identifiers.csv` in wide form (one row per instrument, one column per scheme, each non-empty cell one record), refusing unknown instruments, repeated rows, shared values and malformed standard codes (ISIN, CUSIP and SEDOL check digits; FIGI shape; numeric conId). `IdentifierMap` gives both directions (`valueOf` to send, `instrumentOf` to receive) and `requireComplete`, so an adapter refuses at startup an instrument it has no name for, where the original warned per order. Retiring an identifier within a run is deferred. Samples in `tests/fixtures/universe/identifiers.csv` for all 13 instruments. |
| `Universe` and `UniverseMember` (schema C) | **Written and tested (2026-12-05).** A universe is a named, dated, complete set of instrument ids, and an index's constituents, a screen and a trading list are all one: the original's `Index`..`Index_4` slots and per-date constituent files become memberships with no limit on how many sets an instrument is in. `Universe` (key `universeId`) announces a snapshot with its `memberCount`; `UniverseMember` (key `universeId|instrumentId`) carries each member. A later snapshot replaces the earlier entirely, so absence means the instrument left. `UniverseCsv` reads the long `universes.csv` (`universeId,asOfTime,instrumentId[,description]`), derives the headers, checks every member against the instrument master, and orders records for publication (by time, header before members). `UniverseSets` assembles a snapshot privately and swaps it in only when complete, refusing members with no announced snapshot, surplus members and snapshots not newer than the one in force; each snapshot published at its own `asOfTime` gives point-in-time membership in a backtest. Hedge factors stay in strategy configuration. Samples in `tests/fixtures/universe/universes.csv`. |
| `TradingRestriction` (schema D) | **Written and tested (2026-12-05).** The original's `TradeAbilityRestriction` (six booleans) and `TradeUniverse`'s per-name state (`tradeAllowed`, `liquidate`, `canShort`) as one state per side of the position: `OPEN`, `REDUCE_ONLY`, `FROZEN`, `CLOSE`, so the contradictions `isConsistent()` caught at runtime cannot be written. Keyed `scope|instrumentId`, scope `ALL` (firm-wide list) or a strategy id; a strategy is bound by both, combined per side as the tighter permission plus a close obligation if either requires one, so a name both halted and liquidated owes the close and refuses to trade it until the halt lifts. `TradingRestrictions` answers `permits(strategy, instrument, position, order)` per side (selling through zero needs the short side's permission too) and `requiredToClose`, in exact decimals. `RestrictionCsv` reads `restrictions.csv` (non-default rows and their lifts; a lift with nothing to lift is refused). Changes intraday like the original's `restforb` topic. Borrow availability deferred to the order layer; enforcement belongs to the order and alpha layer, not yet ported. Samples in `tests/fixtures/universe/restrictions.csv`. |
| `BrokerMapping` (schema E) | **Written and tested (2026-12-05).** What a broker needs beyond the instrument's terms, from the original's `Symbol_Broker`/`Symbol_Exch`/`BrokerUseSymbol`, routing `Exchange` (SMART), `WhatToShowInIBLive` and the per-contract `longFuturesCutOff`/`shortFuturesCutOff`. Two levels keyed `broker|level|subject`: a ROOT record says once what a contract family shares (CL on NYMEX, MIDPOINT), an INSTRUMENT record what is particular (a contract's cutoffs, a stock's routing); `BrokerMappings.resolve` merges them field by field, reports each field's source, and defaults the broker symbol to ours (the rootSymbol for a derivative). Cutoffs are refused on a ROOT record and after the exchange's last trade date, which stays on the Instrument instead of being shortened as before; turning cutoffs into CLOSE restrictions is a later component. `requireComplete` refuses at startup an instrument a broker cannot address. The working tick size goes to strategy configuration. `BrokerMappingCsv` reads `broker_mappings.csv`. Samples for IB. |
| Universe gateway and universe clients | **Written and tested (2026-12-07).** Every reference record now routes on a new `publicationTime`, while `asOfTime` keeps when the record last changed. `UniverseGateway` (`universe` package) loads the five files a run configuration names (`components.<name>.kind: UniverseGateway`) and publishes, high priority, the latest record per key in force at the run's start dated to the start, then each change dated during the run at its own time; at one instant instruments, identifiers, broker mappings, universes with their members, restrictions; nothing published before the instrument it names (a check on publication times, since a last-modified time says nothing about when an instrument began). `subscriptions()` gives every topic and key. `UniverseActor` (Java) and `UniverseActor(BeaconActor)` (Python) keep it all in one `UniverseView` (instruments, identifiers, sets, restrictions, broker mappings) and route everything else to `onData`; `PositionManagerActor` now extends it, its instrument handling unchanged. Found while building: the catalog treated a republished identical instrument as a conflict, which would have crashed every resumed run (fixed: `publicationTime` is not part of the description); and a universe containing crypto stops the position manager, since D1 still caps positions at whole units (open, see Next). Python ports the five lookups rule for rule and is tested on the Java gateway's own stream (`timeline_2024-03-01_2024-06-30.jsonl`). The recorded demo still feeds its own single instrument. |
| `PositionManager` | **Written and tested.** `manager` package: owns one tracker per `AccountingIdentity`, resolves instruments through the catalog, books `Execution` and `Cost`, holds what it cannot book. The rewrite of `MonoStrategyPositionManager`'s 350-line `switch` as one typed overload per datum. Closes a real gap: `applyTrade` validates side, quantity, scale, price and event id but **not currency**, so a mis-denominated fill would have been booked silently. |
| `PositionManagerActor` | **Written and tested.** The beacon binding, in the same `manager` package. pulse-beacon-core is now a dependency at **`provided`** scope: beacon is the container, so this keeps it off consumers' transitive classpaths and out of the staged jar, verified at 0 beacon entries in a 51K jar. A `Position` is published per applied booking, `ID_TRD` for a fill, `CASHFLOW` for a charge and `CACT` for a corporate action, reusing the original's PositionPoint vocabulary. **Every publication is built from the immutable update captured when the event was booked**, carrying that moment's snapshot and mark, and the same updates serve immediate publication, quarantine release, retry after failure and recovery. Two purchases reaching 10 then 17 units are asserted to publish as 10 then 17 on all four paths, which is one contract rather than four accidents: an intermediate state cannot be reconstructed from a later tracker, and before the capture existed each deferred announcement read the final figure and published 17 twice. |
| `Position` carries the accounting identity | **Fixed**, and carried over to `PositionState`. It keyed on `instrumentId`, which predated D4a, so Beacon's one-to-one `(topic, key)` routing admitted a single publisher per instrument and two strategies holding CL published indistinguishable payloads. Now keyed on `accountingKey` and carrying `strategyId`, `portfolioId` and `instrumentId` as fields. Still v1: nothing consumes it, so there is no deployed reader a bump would protect, and the fingerprint changes either way. |
| Received, held, booked, published as states | **Done.** `EventLedger` is the single record of every received event, with `HELD -> BOOKED -> PUBLISHED` enforced forwards only. It replaces three collections and a counter, which is what let an event be both held and booked, and let a lost publication leave nothing behind. Published is now a state, so `bookedButUnpublished()` answers what a subscriber is missing; `Quarantine` became a view over the ledger plus its own incident store. An arriving instrument releases what was waiting on it, which is also the only moment the actor can still publish a release. A real-engine test covers a held fill reaching a live subscriber on release. |
| Ingestion consistency, second pass | **Four follow-up corrections.** Quarantine entries now have receipt identities independent of the business event id, in two stores, so two conflicting payloads are both retained and no booking can delete a conflict record (both were measured under the old `eventId + "#conflict"` key). A blank-id event is retained as an incident rather than reported-and-dropped: a missing dedup identity stops booking, not evidence of receipt. The accounting-spec guard now fires only on a description that would take effect, so the catalog's stale-update rule is not conditional on whether anything traded. And every applied result carries a `PositionUpdate`, enforced by the result's own constructor, so a quarantine release announces its position point instead of being permanently invisible; a failed publication is retained as the original immutable update for `republishUnpublished()`. |
| Ingestion consistency review | **Five findings fixed**, each reproduced first and each previously silent because the books stayed internally consistent: an accounting-spec change diverging from a live tracker's spec; a changed payload under a seen event id treated as a benign duplicate, and with different attribution booking a phantom second position because the kernel's applied-id set is per tracker; a booked event that still read as held; an int64 overflow escaping the manager as an exception that Beacon then swallowed; and published positions losing the identity the manager kept. A real-engine test now covers routing, which the `emit`-override tests could not. |
| Corporate-action datum | **Written and tested.** `schemas/orderflow/corp_action.yaml` with the identity split (a stable `corporateActionId` plus a per-message `eventId`) and the three corrective factors. Whole-unit splits and paid cash distributions are booked; cross-instrument basis transfers stay the separate `applyBasisAdjustment` input, which is the narrowed scope decision rather than an omission. |
| Recovery journal and checkpoint | **Built and tested, with crash equivalence proved.** `EventJournal` plus `ManagerCheckpoint`; the checkpoint is a file (D4c) and the boundary is the last applied journal position. D4d's retention question stands (v1 keeps every id), and the remaining D4b items are listed in `docs/spec-accounting-decisions.md`. **Version-one compatibility is now stated rather than claimed.** A checkpoint embeds the payload of every event it retains, so a version-one file can contain corporate actions written before the amount and currency fields existed. Share-only ones migrate, because absent amounts are genuinely zero there. Cash-bearing ones **do not, and that break is declared**: such a payload states a net movement and nothing else, splitting a net into a gross and a withholding is a guess, and the two are booked to different terms of the identity, so a guess would misstate performance while leaving the identity whole - the one error class the identity exists to catch. Those payloads are quarantined under a receipt that names the break and asks for republication, live and after a restart alike. Accepted rather than engineered around because no such file exists outside a test; claiming unqualified version-one recovery would have been the false part. |
| Remaining events + actor wrapper | **Blocked on D5**, deliberately. D5's prerequisite, essential-actor failure propagation in pulse-beacon, is now met (S6); what remains is confirming D5 itself. D1 to D4a and D4c are settled. |
| Post-split quote eligibility | **Implemented, and its limit documented as an adapter contract.** A split records a **valuation floor** at its event time, persisted in the checkpoint and independent of the mark it invalidated, so a restart cannot forget that the unit changed; a quote at or before the floor is refused as priced in the old units. That rule is a **proxy and is named as one**: a timestamp says when a market was observed, not which unit its price is in, so arrival after the split is not proof of post-split pricing. The adapter therefore owes three guarantees, written into `PositionManager` and `quote.yaml`: `quoteTime` is the venue's observation time rather than a receipt time, prices are expressed in the units in force at that instant, and the action's event time is when the new unit takes effect. The residual risk is stated rather than hidden - a publisher violating the first two can still mark a post-split position at a pre-split price - and closing it needs the quote to carry its own pricing basis, which is a deferred schema change. |
| One-run end-to-end scenario | **Written, and extended to both outputs.** Six ticks: two fills held with nothing to describe their instrument; the instrument a tick later, so **both releases cross a tick boundary** and are published under the later time; a foreign-currency distribution that stays quarantined; a paid distribution with withholding whose first publication fails and is repaired on the live bus; a split; a pre-split quote refused by the floor; a post-split quote accepted; and a last fill whose publication is left **outstanding on purpose**, so the checkpoint has something to carry and the restart something to recover. Both output streams are registered and recorded, which is what makes the split's withdrawn valuation visible at all. It then asserts the accounting (39 units, income 100, withholding 15, cash -915, residual 0), the exact published sequence with both times, that a released point's publication time is later than its accounting time and never earlier, that the split's **state** reports `NO_QUOTE` with no mark, what is in quarantine by name, that exactly one point is owed and which, and after the restart that every accumulator matches, the floor and mark survive, and the outstanding publication is recovered and sent under the new run's clock. **The restart runs in a second real engine publishing both outputs**, which is the part that matters: adopting into a capturing actor configured for positions alone was what let the recovery delivery gap go unnoticed here, since it had no state output from which a dropped obligation could show. The two recovery cases, "both outputs failed" and "only the state failed", are pinned by real-engine tests asserting exact deliveries, fresh publication times and no remaining obligations. |
| Accounting time and publication time, on both outputs | **Closed, and it was the blocker.** `Position` and `PositionState` each carry two times: the accounting time of the transition (`positionTime` / `stateTime`) and the `publicationTime` the message went on the bus, which is now the routing time. One of the two has to be the routing time and it has to be the publication time, because the bus refuses an event stamped before the current simulation time: a point published under the accounting time of a transition that happened earlier was not merely confusing, it could not be published at all. A release across a tick boundary was booked, retained and permanently unsendable; it now goes out, under the later time, carrying the earlier one as data. A republished point keeps its accounting time and takes a fresh publication time, so a retry is visibly a retry rather than a second position at a second moment, and a point recovered from a checkpoint is re-offered under **this** run's clock, seeded from Beacon's `onStartUp` because adoption happens before the first dispatch. The old `A_Datum` drew the same distinction; collapsing it cost more than the field saved. |
| Per-output obligations survive a restart | **Fixed; the live fix did not reach recovery.** The checkpoint stored a serialised compact position per owed event and nothing else, which is exactly the shape of the bug: it could record "the position output is owed" and could not record "the state output is owed". Both halves were reproduced. With **both outputs failed**, recovery delivered the position, marked the event `PUBLISHED` and dropped the state obligation in silence. With **only the state failed**, the checkpoint stored nothing, so recovery republished from the unannounced update and sent the position a **second** time. The checkpoint now stores the obligation itself - `PendingPublication(eventId, owesPosition, owesState)` - and recovery runs through the same `publishUpdate(update, wantPosition, wantState)` the live retry uses, rebuilding the point from the unannounced update the checkpoint already carries rather than keeping a second copy that could disagree with the first. An event with no recorded obligation was never published at all, so every configured output is owed. Checkpoint version 3; a version-2 pending entry migrates to "the position was owed, and nothing is known about the state", which is faithful because that is all version 2 could express. |
| HALT applies to every path that can book | **Fixed.** `retry()` and `retryAll()` did not check the latch: with `halted=true`, retrying a held split booked it and doubled the position from 10 to 20. A halt covering only the feed is not a halt, and is worse than none, because the latch is what anybody looking would trust. Every booking entry point now goes through one guard. **Publication repair is deliberately exempt and documented as such**: `republishUnpublished()` and `adoptRecoveredPublications()` move nothing in the books, they finish delivering points already booked, and refusing them would freeze the books while leaving subscribers permanently behind them. |
| Delivery tracked against the configured outputs | **Fixed, three ways wrong before.** An actor publishing only states never marked anything published, so every event it handled sat in `bookedButUnpublished()` as a gap that did not exist. An actor publishing both marked an event published when the compact view succeeded and the state did not, so a configured subscriber was silently missing points the books said had gone out. And a failed state was dropped rather than retained, on the reasoning that the next mark supersedes it, which is true of a mark-driven point and false of a booking's, whose cash and realized-PnL totals as they stood at that event are restated by nothing later. An event is now PUBLISHED when **every** configured output has taken it, each output is retried only if it is still owed, and an actor with no outputs discharges an empty duty rather than accumulating an un-clearable backlog. |
| Split valuation withdrawn before the point is captured | **Fixed.** The withdrawal ran after `book()` had captured the update, so the captured mark was the pre-split one and the published state valued the post-split quantity at the pre-split price, announcing invented profit as `AVAILABLE` in the one place anybody reads valuation. The withdrawal is now part of applying the split rather than a step after it. Only the state stream carries valuation, which is why the recorded scenario now registers both outputs: with positions alone this was invisible. |
| Failure policy for an essential accounting actor | **Defined and implemented, with its limit stated.** `FailurePolicy.HALT` (the default) or `CONTINUE`. The distinction it rests on: bad input is not a failure. A fill for an unknown instrument or a distribution in the wrong currency is quarantined with a reason and the run continues, as designed. This is about the other kind, where something the actor relies on did not hold, which previously escaped `onEvent` into Beacon and was swallowed: the engine carried on dispatching to an actor whose books had stopped being trustworthy, and the only trace was a log line, which is the worst outcome because it looks like success. Under HALT the actor stops booking, the books stand at the last state arrived at properly, later events are refused and counted, and the condition is published as an `ACTOR_FAILED` outcome, with refusals reported once rather than once per event. **It now stops the run when it should.** Under HALT the actor also calls Beacon's `failTerminally`; registered `ActorFailurePolicy.ESSENTIAL`, which is how the scenario registers it, the run fails with the actor named in `RunOutcome.failedComponents()` and nothing further is dispatched, so no downstream actor runs on stopped books. Registered `ISOLATE` the failure is recorded as non-fatal and the run continues with the actor halted, as before; `CONTINUE` does not escalate at all. One consequence is pinned by `EssentialAccountingActorTest` rather than hidden: under ESSENTIAL the `ACTOR_FAILED` outcome published on the way out is not delivered, because nothing is dispatched after the failure; the run's own outcome carries it instead. |
| ~~Open defect: a release across a tick boundary cannot be published~~ | **Closed** by the two times above; the characterisation test that pinned it now asserts the fixed behaviour. Recorded here because the reasoning is worth keeping: it was found by the scenario and asserted rather than described. Two correct rules collide: a deferred update must report the position as it was, under the event time of the transition it describes, and the bus refuses an acausal publish - an event stamped before the current simulation time. So a fill held past its own tick, released when its instrument arrives later, is booked, retained and **unsendable**; the same applies to every pending publication recovered from a checkpoint. Nothing is lost, and the lifecycle correctly reports it as booked-but-unpublished. What is undecided is how a published position carries **two** times - the accounting time of the transition and the bus time of the publication - which the old `A_Datum` distinguished and `Position` currently collapses into one `positionTime`. A schema decision, not a bug fix, so it is raised rather than taken. |
| `EventOutcome`: what produced no position, as events | **Written and tested.** `schemas/common/event_outcome.yaml`, 12 fields. A recording holds what travelled the bus, and everything the manager declines to do travels nothing: a held fill, a quarantined distribution and a publication that threw were visible only in the run's console log, which is prose, is not ordered with the data, and cannot be filtered or followed. They are now ordinary events on their own topic, the same move pulse-beacon made for engine and gateway transitions. Six codes: `QUARANTINED`, `RELEASED`, `PUBLICATION_FAILED`, `PUBLICATION_REPAIRED`, `QUOTE_REFUSED`, `UNHANDLED`. A benign duplicate is deliberately **not** among them: nothing moved, which is the deduplication working, and in a replay those are routine enough to drown the stream meant to clarify it; a *conflicting* duplicate is quarantined and so appears like any other. Keyed by **component**, not by a constant, because beacon refuses a conflicting `(topic, key)` registration and a constant would stop a second manager being registered at all, which is the lesson `Position` learned by keying on `instrumentId`. Opt-in: no topic, no reports. Reporting never disturbs the run - a report that cannot be published is counted and dropped, the one publication failure not retained, since retaining them would have a failing bus build an ever-growing queue of reports about its own failure. Carries **two times**: `outcomeTime` is when the manager reached the outcome and `eventTime` is the event it concerns, which is also what lets a release across a tick boundary be reported even though its position cannot be published. |
| `Position` removed: one published view | **Done, 2026-11-27.** `PositionState` contains every field `Position` had, and a revaluation is told apart from a booking by `positionPoint` (`ID_MARK`), so the compact view added nothing a subscriber could not read. What it did add was a second publication per event that could succeed or fail independently, which is where the per-output obligations, checkpoint v3 and both recovery-delivery defects came from. The actor now publishes `PositionState` only; an event is `PUBLISHED` when its state reached the bus. **Checkpoint version 4** drops the pending list, because every owed booking is already an unannounced update. Older files migrate on read: an entry that owed the state stays owed; one that owed only the position had its state delivered, so it is completed (ledger `PUBLISHED`, update removed) rather than sent twice; v1 and v2 entries were first resolved the same way, which a review on 2026-12-03 rightly called a guess: those versions never recorded whether the state reached subscribers. Such a file is now refused, a declared compatibility break (none exists outside a test), and a v3 entry must state `owesState` explicitly. Found while doing it: reading the checkpoint through a JSON tree, which the migration needs, parsed numbers as `double` and dropped scale (cash `-396025.50` restored as `-396025.5`); the mapper now keeps exact decimals, and `RecoveryEquivalenceTest` is what caught it. |
| Persistence connected to the run lifecycle | **Done, 2026-11-27.** Until now recovery was proven but only tests called it. `ManagerStore` owns `<run>/<name>/` and the actor drives it: start checkpoint and an empty journal at `onStartUp`, a checkpoint every N bookings if configured, the final one at `onShutDown` and, best-effort, at `onAbort`. A restart is a new run resuming from its predecessor's folder into one of its own, never an append, and each checkpoint names the run it resumed from; the predecessor's journal is opened read-only, because opening it normally repairs a torn tail in place and that folder is not the new run's to change. A resumed actor delivers what was still owed on its first dispatch, under the new run's clock. Durability is explicit, `PER_EVENT` by default, `AT_CHECKPOINT` for replays, not inferred from the operating mode, which an actor cannot see. Every published state is also written to `<name>-states.csv` for analysis, the successor of the original manager's state CSV: schema columns in order, exact decimals, absent as empty. The recorded scenario now runs as two recorded runs, the second resuming from the first. |
| Valuation points and run configuration | **Done, 2026-12-01.** D6: at scheduled `SOD`, `EOD` and intraday `IDY` points every position is published at one common time, each at its instrument's latest mark, flat positions included and never-quoted instruments `NO_QUOTE`; per-quote publication is off by default; `EOD` checkpoints. The manager stays clockless: a `ValuationClockGateway` emits `HeartBeat`s keyed by point, registered after the quote feeds so a quote stamped exactly at a point counts, which `ValuationPointsTest` pins through a real engine. Everything is configured by the `finance.position-server` section of pulse-beacon's new run configuration, bound to `PositionServerConfig`, whose resolved values a recorded run saves as `config.yaml`. |
| Corrections: `EventVoid` by replay with exclusion | **Done, 2026-12-04.** D7. A void rebuilds the voided event's position from the ledger, which carries every booked event across the chain of runs where a run's journal does not, re-applying it in application order without the voided event: no opposite trade, so realized PnL and every accumulator come out as if it had never been booked. A replacement on the same position takes the voided event's place, arriving before or after the void, across restarts. The original is kept as `VOIDED`; the corrected state is published as `COR-TRD`, `COR-CASHFLOW` or `COR-CACT`. Each booked ledger entry carries its application order (`bookedSeq`), persisted from checkpoint v5; pre-v5 history has none, and a void reaching into it is held rather than replayed in a guessed order. The valuation floor follows the splits still in the books and a mark is kept only if taken after it, which now also applies when a split is booked. Found while building it: the actor never published a void's result, since voids used to be held, and one kernel-apply step is now shared by booking and replay so the two cannot drift. `CorrectionTest`, 18 cases against reference managers. |
| Portfolio layer | **Not started.** |

**Version relationship.** Maven `0.1.0-SNAPSHOT` ↔ Python `0.1.0.devN` during development;
`0.1.0` ↔ `0.1.0` at release. Enforced by `scripts/check_versions.py` in CI, which also refuses a
tag whose Python version still carries `.dev`.

**The release gate is the mechanism that keeps the installation criterion honest.** The acceptance
tests in `tests/test_installation.py` skip during development but **fail** under
`PULSE_FINANCE_RELEASE=1`, which CI's `release` job sets. Skipping is a development convenience,
never a release outcome; an acceptance test that can only skip is decoration.

**Scope of the classpath guard.** It scans *application-facing* trees (`examples/`, `docs/`) only.
Finance's own bootstrap under `src/` may legitimately locate and contribute its bundled JAR; that is
the work the package exists to do. The requirement is that the work never lands on an application
developer.

### Review of 2026-10-13: findings resolved

| # | Finding | Resolution |
|---|---|---|
| 1 | **High**: D2/D3 specified inconsistent PnL. The realized formula multiplied proceeds but not the removed cost; the unrealized equation read a rounded VWAP back into accounting | Realized is now `( −signedClosedQty × price − costRemoved ) × multiplier`: the multiplier scales the **whole** bracket, because the notional is stored unmultiplied. The earlier form turned a realized 60,000 into **1,558,500** at CL's multiplier of 1000. Unrealized is `( signedPosition × mark − signedNotional ) × multiplier`, exact. The remaining notional is updated by **subtracting the allocated cost**, which is what makes the identity exact when `costRemoved` rounds: the same rounded quantity appears negated in `realized` and in `notionalAfter`, and they cancel. Both implemented, not only specified. Note the original did the unrealized form correctly (`PosPnLTracker:207-208`); the draft was a regression from it. |
| 2 | **Medium**: legacy `PositionState` mappings were wrong: `posVwap` was described as already divided, and `cumulPnl → cumulativeNetPnl` as a rename | `posVwap` holds the **signed cost notional** (`getUnitVwap()` divides on read at `:459-472`; it accumulates additively at `:331`), so it maps to `signedNotional` unchanged, and `positionVwap` is a *conversion*. `cumulPnl` is `cumulRealzdPnl + _unRealizedPnl` (`:211`) with **fees not subtracted**, so it is gross: it maps to `cumulativeGrossPnl`, and a derived `cumulativeNetPnl` is new. Both corrected in `docs/spec-position-state.md`, with conversions distinguished from renames in a table. |
| 3 | **Medium**: integral quantities could still exceed `int64` | `requirePublishable` validates the **resulting** position against `Long.MIN_VALUE`/`MAX_VALUE` before any commit, and on opening and restore. Reproduced: `Long.MAX_VALUE` units plus one more is now refused, while a short reaching `Long.MIN_VALUE` is allowed; the range is asymmetric. |
| 4 | **Medium**: D4 was not a complete protocol | Accepted, and acted on since: D4a, D4c and the boundary are decided, and the items that remain open are enumerated in `docs/spec-accounting-decisions.md` rather than here, so there is one list and it is the current one. |
| 5 | **Smaller**: `Set.copyOf` does not preserve insertion order, and the release-ref check accepted `release-next` | The false ordering claim is gone; `canonicalExecutionIds()` imposes a sorted order so two trackers that applied the same ids in a different order produce identical checkpoint bytes. The release gate now requires a **full 40-hex commit SHA**: `release-next` and even `v0.4.0` are rejected, because tags and branches can both be moved. |

### Review of 2026-10-11: findings resolved

| # | Finding | Resolution |
|---|---|---|
| 1 | **High**: a failed trade left partially modified state (cash, fees and the execution id moved before the opposing-trade division could throw) | `applyTrade` now computes the entire next state into locals and commits only on success, recording the execution id **last**. Verified against the reported repro: buy 1@100, buy 2@101, sell 1@102 fee 1: cash, position, fees, notional all unchanged, id not claimed, retry re-throws instead of reporting a duplicate, and the same id applies normally once the trade is viable. |
| 2 | **High**: a flat position required a positive mark, breaking `external-cash-flow-no-trades`; and a universal `price > 0` guard reinstated a restriction this very review had rejected | `unrealizedPnl` / `positionValue` return zero for a flat position **without consulting the mark**. Prices and marks are now any finite decimal: only quantities must be positive. A negative-price case (CL at −37.63) is a test. The `price <= 0` guard was my own regression against a defect I had myself documented. |
| 3 | **Medium**: schema and kernel disagreed, with no conversion contract | The kernel now **rejects a non-integral quantity**, so it cannot reach a state `signedPosition: int64` cannot carry; the failure lands at the trade, not at publication. The full two-way mapping (including flat VWAP → `0`, and that a `Position` is a published view, **not** a recovery record) is documented on `schemas/position.yaml` so it travels with the contract. |
| 4 | **Medium**: the "recovery" constructor was not a recovery contract | Split into three named entry points: `startingFlat`, `openingPeriod(cash, pos, vwap, **mark**, mult)` and `restore(PositionSnapshot)`. Opening a period mid-life records `openingUnrealizedPnl` and nets it out. **This also fixed a latent identity break**: with the baseline at the mark and unrealized at the VWAP, the two sides of the reconciliation disagreed by exactly the pre-existing gain. The identity's unrealized term is now `unrealizedPnlThisPeriod`. `restore` preserves totals, baseline and applied execution ids. |
| 5 | **Medium**: release CI resolved pulse-data and pulse-beacon at finance's own tag | `PULSE_DATA_REF` / `PULSE_BEACON_REF` are pinned independently; the `generator-pin` job checks out pulse-data at the revision `generator.pin` names; and the release job refuses to publish while either ref still tracks a branch. |

### Verification

**Local verification on 2026-10-19** (baseline `556863c`):

- Java: `mvn -B -ntp -f core/java/pom.xml test` in the `pulse` conda environment:
  **56 tests, 0 failures, 0 errors, 0 skipped, BUILD SUCCESS**.
- Python: `python -m pytest -q tests`: **37 passed, 0 skipped**, the installation tests among them
  running against wheels installed offline into a clean environment outside the checkout.
- The installation criterion is **met**: both providers load under a plain `start_jvm()`, exact
  decimals survive a tagged-JSON round trip, and engine delivery is asserted directly.

**Local verification on 2026-10-13:**

- Java: `mvn -o -B -ntp -f core/java/pom.xml verify` using the `pulse` conda environment:
  **31 tests, 0 failures, 0 errors, 0 skipped, BUILD SUCCESS**.
- Python: `python -m pytest -q -p no:cacheprovider tests`: **19 passed, 4 skipped**. The four
  installation tests remain placeholders, not evidence of installed-package acceptance.
- `python scripts/check_versions.py`: passed, development versions agree.
- `bash regen.sh --check`: passed, committed bindings match the pinned generators.

- **Accounting**: 13 dynamic fixture cases + 13 unit tests in `PositionTrackerFixtureTest`,
  including one regression test per review finding.
- **SPI discovery**: `FinanceDatumTypeProviderTest` (5 tests) proves the registry resolves
  `Position` by `TYPE_ID` **from the classpath alone**: nothing calls `DatumTypeRegistry.of(...)`;
  discovery goes through `ServiceLoader` reading `META-INF/services`, as it will from the published
  JAR. It also pins `packageVersion() == "0.1.0.dev0"`, which is what proves `regen.sh`'s explicit
  `--package-version` defeated the generator's silent fallback to pulse-data's own version.
- **Shared fixtures reach the Java classpath** via `<testResources>`, confirmed in the build log:
  *"Copying 1 resource from ../../tests/fixtures to target/test-classes/fixtures"*.

**Previously recorded mutation checks** (not repeated in the 2026-10-13 status refresh):

| Mutation | Result |
|---|---|
| Comment out the `META-INF/services` entry (i.e. forget to register the provider) | 2 errors, BUILD FAILURE |
| Point `Position.TYPE_ID` outside the provider namespace (`com.example.rogue.Position`) | 1 failure + 2 errors, with the registry's own message: *"provider 'com.inventzia.pulse.finance' type 'com.example.rogue.Position' is not under its namespace"* |

That second one also turns an earlier *claim* into an observation: the namespace rule is enforced at
startup and names the offender, as the datum-ownership decision asserted.

**What remained unverified at that date** was the installation criterion proper: discovery was
proven from a classpath but not from an installed wheel and JAR in a clean environment outside the
checkout. That is now closed, as recorded in the 2026-10-19 entry above. What is still unverified
is remote CI behaviour, which has not been observed in any of these reviews, and publication, which
waits on a published pulse-beacon carrying `jvm_classpath` discovery. The Python shadow
transliteration remains useful for reasoning about the algorithm, but it is no longer the primary
evidence; the Java suite is.

### Repository inventory

Measured at `556863c`.

| Path | Lines | |
|---|---|---|
| `core/java/.../position/PositionTracker.java` | 819 | the accounting kernel |
| `core/java/.../position/InstrumentSpec.java` | 110 | D1: multiplier, currency, quantity scale |
| `core/java/.../position/{TradeOutcome,PositionSnapshot,Side}.java` | 200 | case decomposition, restore record, side |
| `core/java/.../schemas/{Position,FinanceDatumTypeProvider}.java` | 125 | **generated** |
| `core/java/.../position/PositionTrackerFixtureTest.java` | 477 | 13 fixture cases + 13 unit tests |
| `core/java/.../position/{Reconciliation,EventDeduplication,InstrumentSpec}Test.java` | 433 | identity, dedup, spec guards |
| `core/java/.../schemas/FinanceDatumTypeProviderTest.java` | 97 | SPI discovery, mutation-tested |
| `schemas/position.yaml` | 113 | owned here; carries its own conversion contract |
| `src/inventzia/pulse/finance/schemas/*.py` | 93 | **generated** |
| `tests/fixtures/position_accounting.json` | 666 | 13 cases / 25 asserted steps, cross-language |
| `tests/test_*.py` | 703 | identity check, build guards, installed-wheel acceptance |
| `regen.sh`, `generator.pin`, `check_versions.py`, `_build_backend.py`, `stage-runtime-jar.sh` | 461 | build metadata, one authoritative pin, jar freshness and content guards |
| `docs/*.md` | 771 | the three specs |
| `.github/workflows/ci.yml` | 263 | 5 jobs, release gated |

### Open

Refreshed 2026-11-27; the status table above is the detail, this is the short list.

1. **Publication, not installation.** The installed wheel and JAR experience is implemented and
   verified in a clean environment outside the checkout, and remote CI is green. What remains is
   that publishing finance requires a published pulse-beacon (0.4.0, carrying `jvm_classpath`
   discovery and `ActorFailurePolicy`); CI pins a pushed beacon commit, and the `execution` extra's
   floor must become that published version before finance is published.
2. **D5 confirmation.** Its prerequisite, essential-actor failure in pulse-beacon, is met as of
   beacon `867b438`, and the manager is registered `ESSENTIAL` in the scenario.
3. **D4d, retention.** Every applied id is kept, so the checkpoint grows over a chain of runs.
   Bounding it needs a scoped business-event sequence or a redelivery contract.
4. **D2's open half**: supported input scales and magnitudes, and settlement semantics.
5. **Deferred, named**: a corporate action's `supersedesEventId` applied directly as a void plus
   replacement (D7 handles the explicit `EventVoid` form), receivables and payables,
   quote staleness (including restored marks after a restart) and a quote's own pricing basis,
   a trading calendar for valuation points (D6 runs every calendar day), a valuation day across
   midnight, a generic CSV sink in pulse-beacon to replace the
   finance-local `StateCsv`, journal segmentation for multi-day live runs, and Python actors under
   `ESSENTIAL` (the Python streamer still catches handler errors itself).
6. **Later integration**: the portfolio layer, the order-lifecycle family, and a first real adapter.

Closed since the previous list: `PositionState`; the fill, corporate-action and journal datums;
the two times on a published point; the remaining D4 protocol items (D4b); persistence tied to the
run lifecycle (D4e); and the removal of `Position`.

### Next

Proceed in this order:

1. **Confirm D5**, then finish the actor wrapper's remaining events against it.
2. **Release pulse-beacon 0.4.0** and move finance's dependency floor and CI pin onto it.
3. **Decide D4d**, before checkpoints of long-lived chains become large.
4. **Start the portfolio layer** above `PositionManager`, consuming `PositionState`.

The corrected notional-based arithmetic, scale-12 HALF_EVEN division, atomic trade application and
int64 range checks are already implemented and tested. The next numerical work is confirmation and
persistence verification, not replacing the former exact-or-throw implementation again.

---

## Package `position`

**Source:** `Old/j_algotrading_infrastructure/Core/JavaCepFinance/src/com/algotrading/cep/finance/position/`
plus `.../finance/data/position/` (the datum types) and `JavaCoreLib/.../money/Money.java`.

**Reviewed:** 2026-10-11. All nine classes read in full, plus `Money`.

### Inventory

| Class | Lines | Role |
|---|---|---|
| `data/position/Position` | 109 | wire datum: signed size + VWAP |
| `data/position/PositionState` | 361 | wire datum: full position + PnL snapshot, `Money`-typed |
| `data/position/PositionPoint` | | enum: why a point exists (`ID_TRD`, `SOD`, `EOD`, `CASHFLOW`, `CACT`, …) |
| `PosPnLTracker` | 680 | the engine, one instrument's position, VWAP, realized/unrealized PnL |
| `MonoStrategyPositionManager` | 1413 | event-driven client: subscribes fills/quotes/bars, owns trackers, publishes states |
| `PosPnLPortfolio` | 494 | aggregation across names, hedge factor, ANV, beta-adjusted delta |
| `MonoStrategyPnLTracker` | 300 | portfolio-level listener + EOD mark/write |
| `PosManagerTopics` | 81 | topic naming convention |

### Strengths, to keep by design, not by inertia

1. **The State / Instantaneous split.** `PosPnLTracker` separates recoverable state from
   `_`-prefixed reporting fields that are derived and need no recovery. That distinction is exactly
   what pulse's recording/recovery model wants, and it is rare to find it drawn correctly in advance.

2. **Dual PnL as a reconciliation design.** `pnl1` accumulates trade-by-trade PnL; `pnl2` derives
   from the cash balance including fees. Two independent routes to the same number is the right way
   to catch a position-accounting bug.

   comment: Keep both calculation paths, but define their reconciliation equation before comparing
   them. In the old implementation, processFeeSum reduces cash without reducing realised trading
   PnL; external cash flows also change equity. An unchanged-price trade followed by a fee of 1 can
   therefore leave gross trading PnL at 0 and equity change at -1. Define gross trading PnL, fees,
   external cash flows and net PnL separately, with a shared opening baseline; direct pnl1 == pnl2
   is not a valid general invariant.

3. **The trade case analysis is genuinely complete.** `processTrade` handles open, add, reduce, close
   and, the case most implementations get wrong: **overshoot**: crossing through zero is split into
   a close of the old position plus a fresh open, each priced correctly. This is the single most
   valuable thing in the package.

   comment: The case decomposition is worth preserving, but completeness of the branches is not
   proof of correctness. Validate open/add/reduce/close/reversal in both directions against
   independently calculated fixtures; do not treat legacy outputs as authoritative where precision
   or accounting defects are already known.

4. **`posVwap` stored as signed notional**, not as a price. Accumulation becomes additive and the
   division is deferred to `getUnitVwap()`. Correct choice.

5. **Corporate actions are a first-class event** (`DTM_INTID_CACT`, `PositionPoint.CACT`), not an
   afterthought. Likewise the fill's receive-time vs exchange-time distinction, and carrying
   `Currency` + decimal scale explicitly rather than assuming USD.

6. **The portfolio layer has real content**: hedge factor, ANV, notional delta as a percentage of
   ANV, beta-adjusted delta. That is a risk surface, not a sum.

### Weaknesses

#### Fatal, the money model cannot be ported as-is

`Money` wraps `BigDecimal`, and its arithmetic (`plus` / `minus` / `multiply` / `divide`) is clean,
with currency checks. But every **entry and exit** routes through `float`: `create(float …)`,
`set(float …)`, `cloneMe()` via `BigDecimal.valueOf(getFloatValue())`, and `getRoundedValue()` via
`new BigDecimal(Float.toString(…))`. Measured:

```
exact            after one cloneMe()      getRoundedValue(2)
123456789.12  →  123456792            →  123456792.00    $2.88 lost
1234.5678     →  1234.5677490234375   →  1234.57
99999999.99   →  1.0E+8               →  100000000.00    $0.01 lost
41.07         →  41.06999969482422    →  41.07
```

All five realistic values lose precision through `float`; none through `double`.
`PosPnLTracker.cloneMe()` clones **17 `Money` fields**, so taking a snapshot corrupts every monetary
figure in it, and snapshots are how state is published and recovered.

At portfolio scale it is worse, because `PosPnLPortfolio.aggregate` computes notionals in bare
`float`:

```
pos=  250,000 × 412.33 = 103,082,500.00  →  float 103,082,496.00   (err −$4.00, ULP ≈ $16)
pos=3,000,000 ×  68.47 = 205,410,000.00  →  ULP ≈ $32
```

A $100M book's notional is quantised to roughly $16.

Separately: **`pnl1` and `pnl2` are never compared anywhere in the tree**: I grepped it; they are
only written side by side into CSV. But the missing piece is *not* a single equality assertion, as an
earlier draft of this review claimed. `processFeeSum` reduces cash without reducing realised trading
PnL, and external cash flows change equity independently, so an unchanged-price trade followed by a
fee of 1 legitimately leaves gross trading PnL at 0 and equity change at −1. `pnl1 == pnl2` is not a
valid general invariant. What is missing is the *defined* reconciliation equation: gross trading
PnL, fees, external cash flows and net PnL as separate quantities over a shared opening baseline:
and only then an assertion over it. See recommendation 5.

#### Serious: correctness rules that were disabled rather than fixed

- `validateTime`'s `throw` is **commented out**. Out-of-order events are silently accepted, which
  corrupts VWAP and realized PnL irrecoverably.
- An invalid price causes a **silent `return`** (that `throw` is commented out too), leaving PnL
  stale rather than failing.
- `price <= 0` is treated as invalid. That is **wrong for crude oil**: and CL is the instrument in
  our own sample data.
- `NaN` is used as the sentinel for an absent bid/ask, with commented-out NaN debug prints left in
  place as evidence of past bugs.
- `Position.adjustValues(float, float)` is **empty**: a split would not adjust the position.
- The corporate-action path does `new BigDecimal(multiplier)` on a `double`
  (`PosPnLTracker:667`). That is the binary-float-into-`BigDecimal` trap: a 1-for-10 reverse split
  factor of `0.1` becomes exactly
  `0.1000000000000000055511151231257827021181583404541015625`, and that is then multiplied into the
  mark price. Use `BigDecimal.valueOf` or, better, carry the split ratio as an exact numerator and
  denominator.
- The same block carries `// TODO a reverse split (merging of odd shares wont work)` and divides the
  signed position with a `(long)` cast (`PosPnLTracker:668`), so a reverse split silently truncates
  the position rather than handling the odd-lot remainder.
- `PosPnLTracker`'s constructor ends `e.printStackTrace(); System.exit(-1);`: a library class
  killing the JVM, and untestable inside an engine.

#### Structural: does not fit the pulse model

- `MonoStrategyPositionManager.onTopicUpdate` is a **single ~350-line `switch` on
  `getDatumIntId()`** across 11 datum types. Pulse's `onEvent(Topic<P>, P)` is typed per topic, so
  this decomposes into one small handler per subscription, a straight improvement, not a cost.
- **File-based state recovery** (`posManagerStateFromFiles`, `setOverrideLoadStateToCustomFile`, EOD
  state files).

  comment: the store was right and stays a file. A checkpoint is a small record, written
  periodically by one owner, read once at startup and never queried, which needs a durable keyed
  write rather than a database. What was wrong was the *record* and the *write*: the file carried no
  applied-event ids and no replay boundary, so it could restore numbers but could neither prevent
  double-application on restart nor know where to resume, and it was written in place (`flush()`
  then `close()`), so a crash during the write lost the state outright. It was a state dump, not a
  checkpoint. See D4 in `docs/spec-accounting-decisions.md`.
  Define the accounting identity (account/book/strategy/instrument as applicable), execution and fee
  identities for deduplication, the precise input boundary included in each checkpoint, and where
  replay resumes. Several fills may share a timestamp, so timestamps alone cannot identify that
  boundary. Specify corrections and reconciliation events, and prove that checkpoint plus replay
  produces the same state as uninterrupted processing before replacing the state-file mechanism.

- **~15 boolean setters** (`setAcceptIncomingPositionStatesAsGoodOnes`, `setNeglectForcedFills`,
  `setMarkOnNewBars`, …) with no validation and order dependence. These should be one immutable,
  validated config record, recorded into the run so a replay is reproducible.
- `run()` is **empty** despite extending `A_RunnableProducerConsumer`: a thread that does nothing.
  The concept is dead; drop it.
- `DatumUpdatePriority.HIGH` encodes "the position manager must see a fill before any strategy reads
  positions". **This maps directly onto pulse-beacon as it stands**:
  `MultiClientEngine.registerActor(actor, …, boolean highPriority)` dispatches high-priority actors
  before normal-priority ones (`MultiClientEngine:207`/`:213`), preserving registration order within
  each group. (An earlier draft of this review claimed beacon had no equivalent; that was wrong.)
  What priority does **not** give you is delivery order of a *derived* event: "the manager is updated
  before another fill subscriber runs" and "a published position update reaches that subscriber
  before it runs" are different guarantees, and only the first follows from priority. See open
  question 1.

- Hand-rolled CSV via `split(",")`; `getFullClassName()` returns `null`;
  `internalPopulateFieldNameToJFieldTypeMap()` is empty. The datum types are half-finished
  hand-written `A_Datum` subclasses.

### Recommendation

**Port the logic closely; replace the data and money layers entirely.**

1. **`Position` and `PositionState` become generated schemas owned by pulse-finance**:
   `BigDecimal`-backed, exactly as `CdfBar` already is, but under
   `com.inventzia.pulse.finance.schemas` with a finance `DatumTypeProvider`
   ([decision](#decision-datum-ownership)). That deletes the hand-rolled CSV, the `null`
   `getFullClassName()`, the empty field maps and the `Money`-vs-`double` inconsistency in one move.
   It makes them SQL-persistable *subject to every field being mappable by `StorageMapping`*, to be
   verified per schema, not assumed.
2. **Drop `Money`; use `BigDecimal` + `Currency` directly**, or rewrite `Money` with no `float` in
   any signature. The arithmetic is fine, the conversions are the whole problem. This is
   non-negotiable: there is no port of `cloneMe()` that preserves money.

   comment: Preserve currency compatibility checks while eliminating binary floating-point
   conversions. An immutable decimal money value is a reasonable replacement; bare BigDecimal and
   Currency fields must still enforce the same checks at every arithmetic boundary.

3. **`PosPnLTracker`'s trade analysis ports close to verbatim**: it is the asset. Change only:
   all-`BigDecimal`, no intermediate rounding to scale before a division, and re-enable the time and
   price validation as real failures rather than `System.exit`.

   **Prerequisite, not an existing guarantee.** The failure channel built for the SQL gateway covers
   *gateways*; actors are isolated instead. `AbstractEngine.dispatchToActor` catches `Exception`,
   logs `"actor threw … isolating and continuing"`, and carries on, so a failed accounting update
   would today leave stale state that subsequent trading decisions consume. An
   essential/observational actor policy is therefore a precondition for this item, with a test that
   a failed accounting update fails the run before any decision can read stale state.

   Equally, all-`BigDecimal` is **not** sufficient on its own: preserve the trade-case structure only
   after validating it against independently calculated fixtures, and settle the numerical policy in
   open question 2 rather than assuming the type change carries it.

4. **`MonoStrategyPositionManager` is a rewrite, not a port.** The 350-line switch becomes typed
   handlers on an `AbstractActor`; file recovery becomes SQL + run recording; the boolean flags
   become a config record. Its *behaviour* is the spec; its structure is not worth carrying.
5. **Add the `pnl1`/`pnl2` assertion** the original built toward, as a test, and as a runtime
   reconciliation check.

   comment: Implement the explicitly defined gross/net/cash-flow reconciliation described above,
   rather than a direct equality assertion. Include fees, deposits/withdrawals and nonzero opening
   balances in both unit tests and the runtime reconciliation policy.

6. **`PosManagerTopics` is superseded.** pulse-beacon topics are typed and constructed by the owner;
   a prefix-string convention class is not needed.

### Proposed placement in pulse-finance

The datum types stay in this repo, generated into their own namespace, see
[Decision: datum ownership](#decision-datum-ownership):

```
pulse-finance
  schemas/position.yaml, position_state.yaml        <- owned here
  →  com.inventzia.pulse.finance.schemas.Position
  →  com.inventzia.pulse.finance.schemas.PositionState
  →  inventzia.pulse.finance.schemas.*
     TYPE_ID: com.inventzia.pulse.finance.*         (enforced by DatumTypeRegistry)
```

`PositionPoint` should become an enum field in those schemas rather than a separate Java type:
**blocked**: enum constraints are not currently supported by pulse-data's manifest normaliser, and
its generators do not produce the proposed enum contract. Either schedule enum support across
generation, manifests and codecs (verifying SQL compatibility), or ship initially with string codes
plus explicit application-level validation. This is an implementation dependency on pulse-data and
the only one this package has.

The logic lands in two sibling subpackages, matching the two concerns the README already names
("position accounting" and "portfolio analytics"):

```
com.inventzia.pulse.finance.position           <- position accounting
    PositionTracker          (from PosPnLTracker; close port, all BigDecimal)
    TradeOutcome             (open / add / reduce / close / overshoot, made explicit)
    PositionAccountingConfig (immutable, validated; replaces the ~15 boolean setters)
    PositionManagerActor     (rewrite of MonoStrategyPositionManager, extends AbstractActor)

com.inventzia.pulse.finance.portfolio          <- portfolio analytics
    PortfolioBook            (from PosPnLPortfolio; aggregation, hedge factor, ANV, deltas)
    PortfolioPnLActor        (from MonoStrategyPnLTracker)
```

Reasoning for the split rather than one `position` package: the old code already separates
per-instrument accounting from cross-name aggregation, and the portfolio layer is the one that will
grow (risk, exposure, attribution). Keeping them apart now avoids a later move. `position` depends
on `portfolio` in neither direction, the portfolio layer reads trackers, so the dependency is
`portfolio → position`, one way.

Build layout: a single `core/java` module (`pulse-finance-core`) mirroring `pulse-beacon-core`, so
there is one place for the Maven coordinates and the shared test fixtures until a second module is
actually justified.

comment: The position/portfolio separation, immutable configuration and single Java module are
sound starting choices. Suggested implementation order: accounting contracts and independent
fixtures → pure PositionTracker → generated finance events → essential actor integration →
checkpoint/replay → portfolio aggregation. Acceptance tests should cover long/short reversals,
fees, cash flows, duplicate executions, nonzero opening state and recovery equivalence before
expanding scope.

### Open questions for this package

1. **Actor ordering.** Does pulse-beacon need an actor-priority guarantee so the position manager
   observes a fill before anything that reads positions, or should position reads be routed *through*
   the manager instead? The second removes the need for priority but changes the strategy-facing API.

   comment: Actor priority already exists, as noted above. The remaining decision is the strategy
   contract: synchronous reads of updated manager state, or decisions triggered by published
   position updates. Test the chosen contract explicitly, including multiple events at the same
   timestamp; do not equate actor invocation order with delivery order of derived events.

2. **Decimal scale.** The old code rounds to `decimalScale` (default 2) at every step, including
   notionals and VWAP numerators, before dividing. The port should round only at presentation: worth
   confirming no downstream consumer depends on the intermediate rounding.

   comment: Replace this proposed rule with an explicit numerical policy. Decimal division can have
   a recurring result, so calculation precision and division rounding must be defined even when
   presentation rounding is deferred. Specify settlement rounding and SQL representation as well:
   StorageMapping currently defaults to DECIMAL(38,12). Test persistence round trips against the
   chosen calculation scale so values are neither silently changed nor unexpectedly rejected.

3. **Position-state recovery semantics.** `setAcceptIncomingPositionStatesAsGoodOnes` and
   `setAcceptIncomingPositionAsRefernceAndReplaceIfMistaken` encode a trust policy for externally
   supplied positions. The replacement config record needs those cases named explicitly rather than
   as two booleans.

   comment: Name the trust policies, and specify whether an external position is a recovery
   checkpoint, a reference observation or an authorised adjustment. Make adjustments explicit events
   rather than unexplained state replacement, with recovery and duplicate-handling rules consistent
   with the checkpoint protocol described above.

4. **Instrument multiplier.** Nothing in the reviewed classes applies a contract multiplier; the
   old system appears to fold it into price upstream. For CL (1,000 bbl) this must be settled before
   PnL is trusted.

   comment: Resolve multiplier placement, quantity representation (including fractional quantities
   or corporate-action remainders), currency conversion and the initially supported instrument
   model before fixing the schemas. These affect the accounting kernel and portfolio aggregation;
   leaving them until after implementation risks a schema and arithmetic redesign.

## A record of the wrong turns in the recovery design

This section exists because three successive assumptions about recovery were wrong, each one
generated work that had to be thrown away, and the pattern connecting them is worth keeping. None of
them came from a requirement. Each was a mechanism inferred early and then defended.

**1. That the checkpoint belonged in SQL.** Nobody asked for a database. The assumption arrived on
its own and then shaped everything downstream: because `StorageMapping` maps scalars and refuses
collections, the applied-event id set looked unpersistable, and "collections cannot be persisted by
the scalar SQL mapper" was written down as one of the things blocking the recovery protocol. It was
not a property of the problem. It was a property of a store nobody had chosen. The same assumption
made the checkpoint a *datum*, which it is not: a datum is published to consumers, while a
checkpoint is read by exactly one process, its own, at startup. The question that dissolved it was
"Why do we need to save it to SQL?", and the answer was that we do not. The old system wrote a file,
and on the choice of store it was simply right. What it got wrong was the record (no applied event
ids, no replay boundary) and the write (in place, so a crash lost the state outright).

**2. That the replay boundary was a time.** Having assumed a database, the boundary was then assumed
to be `(eventTime, sequence)`, which forced a further requirement: since a `sequence` is per topic
and restarts at zero, the boundary had to become a *vector* across topics with a tie-breaking rule
for same-timestamp events from different sources, or two replays of one input could diverge. That
complexity was entirely self-inflicted by choosing time as the boundary. Time is the one thing a
fill is unreliable about: a late fill carries an event time earlier than records already written, so
a time-filtered reader skips it as "before the window" and the fill is lost with nothing to show it
ever arrived (`JsonlReaderGateway.java:108-110`). A position in the journal has none of these
properties. It is single, monotone by construction, and exact.

**3. That a checkpoint bounds duplicate history.** This one took two attempts, and the second was
also wrong, in the opposite direction. The first assumption was that the applied-id set grows
without limit and that trimming it is operational housekeeping. The correction overshot: it claimed
the set only ever has to span the checkpoint boundary to now, since everything earlier is folded
into the cumulative totals. That conflates two different things. Folding an event's financial
effect into the totals preserves the *numbers*; it does not preserve the ability to recognise that
event if it arrives again. Replay is bounded by the offset; redelivery is bounded by nothing the
checkpoint knows.

A watermark was then proposed to close the gap, and cannot, because classifying an arriving event
against a watermark requires knowing its age, and a redelivered old execution **acquires a new
journal position**. Its offset is evidence about when it was recorded, not about when it happened.
Bounded retention needs a property of the event or its source: a business-event sequence with a stable source/epoch scope, a stated
redelivery contract, or a durable dedup mechanism of its own. Until then the set is kept whole, and
that is a decision rather than a deferral.

**The frame that replaces all three.** The state at any moment is a status line plus the events
after it that affect the position. That is the entire protocol. Everything else follows from
requiring two things of it: both halves must be durable, and the join between them must be exact.
The join is what the three wrong turns kept obscuring. An offset into the journal, captured in the
same transition that produces the status line, is an exact join. A timestamp is not.

Two further distinctions are easy to lose here, and were lost at least once each. Making the
checkpoint's *replacement* atomic, by writing a temporary file and renaming it, is a guarantee about
what a reader can observe; it says nothing about whether the saved state and the saved position
agree with each other. And an offset *preserves* an order rather than establishing one: if the
journal is not written in the order the manager applied events, replay reconstructs a different
computation from sound records at sound offsets.

**The pattern worth naming.** In all three cases a mechanism was inferred before the requirement was
stated, and the subsequent design went into defending the inferred mechanism's weaknesses rather
than into the requirement. The list of things "still unspecified" was, on inspection, partly a list
of consequences of an unexamined choice of store. Twice the correction itself overshot, which is the
second half of the pattern: a mechanism discarded tends to take some true constraint down with it.

## Position-affecting events beyond trades: corporate actions

The frame above says "the events after the status line that affect the position", and trades are not
the only such events. A position changes without any trade when a corporate action lands: a split
changes the share count, a share dividend or rights issue adds shares, a cash dividend moves cash. A
recovery protocol that replays only fills rebuilds the wrong state across any ex-date in its window,
and does so silently, because the arithmetic stays internally consistent.

An earlier generation of the old code implemented these. Its conclusion, as remembered by the
author, is that whatever the action is called, its effect on a position reduces to at most three
corrective factors: a **share multiplier** (splits and reverse splits), a **share addend**, positive
or negative (share dividends, issues) and a **cash addend**, positive or negative (cash dividends).
That is the shape proposed for a single generic `CorpAction` datum: the standard event fields, a
free-text `description`, and those three factors.

The intermediate generation on this disk corroborates it. `A_CorpAction` declares
`neutralAddend = 0.0` and `neutralMultiplier = 1.0` and carries a design note explaining why: some
actions are intrinsically additive and some intrinsically multiplicative, and converting one into
the other requires assuming an anchor price, so each action is expressed through its own natural
adjustment and returns the neutral element for the other kind. One generic datum with neutral
defaults is the same idea, made concrete rather than abstract. Only `Split` was ever implemented
there, which matches the recollection that the fuller set lived in a version not on this disk.

Seven points to settle when this is built. They are recorded now because most of them touch
decisions already taken.

**1. Carry the ratio, not a pre-divided multiplier.** A three-for-one split multiplies the quantity
by exactly `3`, so it is the *price* side and the reverse direction that are inexact: the matching
price factor is one third, and a one-for-three reverse split takes the quantity to a third as well.
A single decimal multiplier therefore cannot be relied on to be exact, and an inexact one violates
the kernel's first standing rule, that any new division must be either exact or cancelling. The old
`Split` keeps the ratio as two numbers and divides only at the point of use. Carry `preUnit` and
`aftUnit` as integers and apply them as a multiply followed by a divide, so the division cancels and
no precision is invented.

**2. A split and a share dividend are pure quantity transforms, and the kernel is already shaped for
them.** Because signed notional rather than VWAP is the source of truth, neither action touches
cost. A two-for-one split doubles the position and leaves signed notional unchanged, so the reported
VWAP halves exactly, with no realized or unrealized PnL effect. A share dividend adds quantity at
zero cost, likewise leaving notional alone and lowering the reported VWAP. Had VWAP been stored
instead of derived, both would have required a rounding decision. Here they require none, which is a
direct benefit of the D2 decision and worth stating as a test case rather than a hope.

**3. Classify the cash addend before implementing it.** A cash dividend is income, not trading
profit. `applyExternalCashFlow` would keep it out of gross realized PnL while keeping the
reconciliation identity whole, which is probably right, but it is a reporting decision with tax
consequences and it should be made explicitly rather than by picking whichever entry point already
exists. The old class carried `getTaxPercent` and `isVulontary`, so withholding and voluntary
elections were in view even though neither is in scope for a first version.

**4. Two identities, not one.** A corporate action needs a mandatory event id like every other
mutation, or a replayed split multiplies the position twice. It also needs to be recognisable across
revisions, since actions are announced, then revised, then sometimes cancelled. Those are different
jobs and a single id cannot do both: the kernel deduplicates by ignoring any id it has already
applied, so a revision carrying the same stable id as the original would be silently discarded,
which is precisely the opposite of what a revision must do.

So carry both. A **`corporateActionId`** is stable across the whole life of the action and is what
groups an original with its revisions and its cancellation. A separate **event id** is unique and
immutable per message, including each revision, and is what the kernel deduplicates on. A revision
is a new event that **supersedes** a named earlier one, carrying an explicit reference to it rather
than reusing its identity, and the superseded event stays in the journal because it is what the
earlier state was computed from.

Three times are also in play: ex date, record date and the time the event reached the engine. Only
the last orders the replay, for the same reason as in wrong turn 2 above; ex date is data about the
action, not a position in the stream.

**5. The three factors cannot express a basis transfer, which is the one corporate action already
implemented.** A spin-off moves cost basis to a *different instrument* without changing quantity or
cash, which is exactly what `applyBasisAdjustment` does and what the basis-adjustment term of the
reconciliation identity exists for. A share multiplier, a share addend and a cash addend describe
none of it: each acts within one instrument, while a basis transfer names two and must balance
across them. So the initial scope must go one way or the other, explicitly. Either the first version
is narrowed to splits, share dividends and cash dividends, and basis transfers stay a separate input
as they are today, or the datum carries the transfer and the instruments it moves basis between.
The second is the better shape and the larger job.

Whichever is chosen, a cross-instrument action is **one manager transition, not two**. Removing
basis from one tracker and adding it to another are halves of a single event, and a checkpoint taken
between them describes a portfolio that never existed. This is why the checkpoint is one file per
manager rather than one per tracker, and it is the first real case that demands it.

**6. Late events across an ex-date need a stated interpretation rule.** Preserving the order the
manager applied events reproduces the original computation exactly, which is what recovery requires,
but reproducing a computation is not the same as that computation having been right. A fill that
arrives after a split has been applied, yet executed before the ex-date, is quoted in pre-split
quantities and prices. Applying it in arrival order multiplies it by the wrong basis. The rule has
to be written down: either such a fill is converted to post-split terms on the way in, by its own
execution time against the action's ex-date, or it is rejected for manual handling. What it must not
be is applied silently, because the books stay internally consistent either way and the error is
invisible afterwards. Recovery fidelity and arithmetic correctness are separate properties, and the
journal gives the first one only.

**7. A delisting is a corporate action, and it is the event that makes a position unmarkable.** This
connects the generic datum to the blacklist lifecycle: the transition into "untracked" should arrive
as an event with an id, be recorded in the checkpoint, and be reversible by a later event if the name
returns. That is the recorded two-way transition the blacklist section asks for, and corporate
actions are where it comes from.

Scope note: the proposal is one generic datum with a description, the three corrective factors and
whatever point 5 settles about basis transfers, validated at application level, and explicitly not a
taxonomy of every corporate action. Voluntary actions, elections, withholding tax and
fractional-share remainders are out of scope for a first version and are named here only so that
their absence is a decision.

## Trade messages: review of the old types and a port plan

The goal this serves is `PositionState` driven by real executions, corporate-action records and
quotes for marking. This section reviews the old order-flow types, records what is worth keeping,
names what is missing, and says where each new artefact lives.

### What the old code has

Eleven classes in `JavaCepFinance/.../data/marketdata/exchange/`, one topic prefix each in
`commons/topics/OrderTopics.java`, and contiguous datum ids 30 to 39 in `FInanceDatumIdsPubSub`.

| Class | Role | Datum id |
|---|---|---|
| `Order` | new order request | ORDER |
| `Ack` | exchange acknowledgement | ACK |
| `Rjct` | reject, with `RejctType {ORDER, ORDER_CANCEL, ORDER_MODIFY}` | RJCT |
| `OrderCncl` | cancel **request** | ORDERCNCL |
| `Cncl` | cancel **response**, with `CancelType {ORDER, CANCEL_ACK, ALLORDERS_FIRM, ALLORDERS_TRADER}` | CNCL |
| `OrderMdfy` | modify **request** | ORDERMDFY |
| `Mdfy` | modify **response** | MDFY |
| `Fill` | execution | FILL |
| `TradeReportMessage` | post-trade report, carrying position and VWAP | TRD-REPORT |
| `OrderGiveup` | declared type with **zero fields** | GIVEUP |
| `A_TrdMsg` | **empty marker class** | n/a |

### What is worth keeping

The decomposition. One type per protocol message and one topic per type means a subscriber binds to
exactly what it cares about, which is what Pulse's typed `onEvent(Topic<P>, P)` wants and what
removes the old 350-line `switch` as a side effect rather than as a rewrite.

### What is not

**The parent supplies a marker, not a shared field contract.** `A_TrdMsg extends A_MktDatum` declares no fields, and
`A_MktDatum` adds only `adjustValues`. Every shared field is copy-pasted into each leaf, and the
copies drifted: the exchange timestamp is `oExchTstamp` on `Ack` and `exchTstamp` on `Rjct`, `Cncl`
and `Mdfy`; the ack price is `float oAckPrc` while the order price is `double oPrice` and the fill
price `double filPrice`. There is no inherited contract to port, only an unenforced convention.

Preserve
the useful ability to handle the family generically, without inheriting mutable market-data
adjustment behaviour. A small finance-owned `TradeMessage extends Datum` interface is a reasonable
future contract. Generated Java records cannot extend the legacy abstract class, and the current
generator emits only `implements Datum`; additional interfaces require an explicit generator
enhancement. The flat shared-field convention and its tests are sufficient to start, without
hand-editing generated classes or moving finance vocabulary into pulse-data.

**Acknowledgement and rejection are factored inconsistently.** A new order gets two separate types,
`Ack` and `Rjct`. A cancel gets one type with a discriminator, `Cncl` defaulting to
`CancelType.CANCEL_ACK`. A modify gets `Mdfy`. Meanwhile `Rjct` is unified across all three request
kinds through `RejctType`. So rejection is one type with an enum while acknowledgement is three
types of different shapes. One convention has to win.

**Absence is encoded as `NaN`.** `filCommission` and `filSlippage` default to `Double.NaN`, which is
the same sentinel whose debugging residue is still commented out in the old position code.

### The constraint that shapes the port

pulse-data's generator supports **no `$ref`, no `allOf` and no nested objects**: every schema is a
flat record of scalars, and `StorageMapping` refuses collections. The old parent class therefore
cannot be reproduced as a parent. The shared field block becomes a documented convention plus a test
asserting that every trade message carries it identically. That is stronger than the original, since
the drift listed above would fail such a test.

The shared field block is the cross-language contract, checked in both generated Java and Python.
A Java marker interface has no generated Python Protocol or base-class counterpart today; it is
an optional Java convenience, not the mechanism on which generic family handling depends.
Requiredness is explicit per family: an unresolved inbound execution may lack internal attribution,
while the accounting-ready form must have it. Shared fields do not require inventing absent values.

### Missing types for order flow

**1. Trade bust and correction, absent entirely.** No `TRADE_CANCEL` or `TRADE_CORRECT` execution
type, no bust flag on `Fill`, and nothing anywhere in the old tree. This was survivable there and is
not here: D4a made the event id mandatory with one applied-id set, so a busted fill **cannot** be
undone by resending it, because the kernel would deduplicate it as already applied. A bust needs its
own event type with its own event id, referencing the original execution id. Until it exists the
kernel cannot represent a venue taking a trade back.

**2. Lifecycle notifications with no originating request**: expired, done-for-day, exchange-initiated
cancel. `Cncl.isForcedForUnknowOrders` and `ORDERSTATUS_GAVEUP_WAIT` gesture at these; no message
carries them.

**3. Pending states exist only as order fields.** `ORDERSTATUS_PENDINGCXL` and `PENDINGMDFY` are
ints on `Order` that nothing publishes. With typed topics, a transition no message carries cannot be
observed by a subscriber at all.

**4. No order-status or mass-status request and response.** This bears directly on recovery: after a
crash the order manager must re-learn its open orders from the venue, and nothing models that
exchange.

**5. Modification needs an explicit replacement-chain contract.**

FIX calls `OrderCancelReplaceRequest` an order modification request. It does not require
us to invent two equivalent Pulse commands. `ModifyOrderRequest` can map to it if we preserve the
request/replacement chain and define the quantity semantics. A cancel followed by an independent
new order is a different operation and must not be silently substituted by an adapter.

**6. `OrderGiveup` is a declared type with no fields** and a reserved datum id. Specify it or drop
it.

**7. `Fill` carries no `cumQty` or `leavesQty`.** Leaves is computed on the order
(`Order.java:385`: `abs(oSize) - abs(filledSz) - abs(cncledSz)`). A position manager that sees a
fill for an order it never saw, which the old code explicitly tolerated by falling back to the
fill's instrument id, has no way to know where that order stands.

`cumQty` and `leavesQty` are useful order-state evidence, but they are not prerequisites
for booking a fill into a position. The position manager applies the individual execution quantity
once. Never book cumulative quantity as a new trade, or infer a fill from a status snapshot.
Keep the authoritative fill independently usable when its local order is unknown.

**8. `Fill` cannot express our own accounting identity.** D4a settled the identity as
`(strategyId, portfolioId, instrumentId)`. `Fill` carries neither `strategyId` nor `portfolioId`;
`TradeReportMessage` carries `strategyId` but it is a report, not the event. So a manager would have
to infer the strategy from the topic name, which is exactly the implicit dependence on naming that
D4a removed. Either the execution carries both, or something between the adapter and the manager
attributes them explicitly. This is a requirement our own decisions impose, not a defect of the
original.

### Agreed implementation sequence

Design the lifecycle family in parallel with the accounting inputs, but implement it independently.
Orders and acknowledgements govern working-order exposure; they do not book positions. The first
usable PositionState slice consumes executions, fees, explicitly scoped corporate actions and marks.

| Workstream | Contents | Dependency |
|---|---|---|
| First field review | Common field block, `Execution`, `Cost`, `EventVoid` | Agree identity, attribution, exact values and cost ownership together |
| Next accounting inputs | `CorpAction` and quote/mark type | Set action scope and valuation policy before handlers |
| Recovery and corrections | Journal, durable quarantine, checkpoint, then `EventVoid` handling | Corrective accounting requires retained history and replay with exclusion, not a new kernel primitive |
| Order lifecycle | Explicit request/result family below, status reconciliation and pending states | Designed now; implemented in `ordermanagement`, independently of the position kernel |
| Reporting | `TradeReport` if still useful; local uncertain-outcome notification if needed | Derived from authoritative events/state |

Correction references are designed now; executable bust/correction handling follows the journal.
An opposite-side trade is not a general reversal after subsequent trades have changed cost basis.
Until corrective handling exists, hold unsupported corrections durably and surface them for
reconciliation; do not silently ignore them or claim full live-feed support.

`TradeReportMessage` embeds position and VWAP. Review it as a derived reporting convenience rather
than introducing another authoritative accounting input.

### Conventions to settle before the first schema is written

1. **Acknowledgement and rejection get uniform treatment.** Recommendation: one type per message and
   no discriminator enums. Typed topics give a handler per type for free, and the enums exist only
   to compensate for one class serving two purposes.
2. **Routing keys differ by family, deliberately.** `Execution` keys on `instrumentId` so position
   trackers route; lifecycle messages key on the stable internal order id so order trackers route. The old
   code keyed fills by `datumKey` with a fallback to the instrument id, which is the same intent
   without the guarantee.
3. **Business identity and event identity are separate fields**, as the corporate-action discussion
   already settled for `corporateActionId`. For an execution the venue's `filExchId` is the business
   identity and the event id is what the kernel deduplicates on.
4. **Exact decimals and explicit absence.** Prices and monetary fields are decimals, sizes are int64
   under D1's `WIRE_MAX_QUANTITY_SCALE`, currency is a code, and an absent commission is absent
   rather than `NaN`.
5. **Enums are string codes** until the generator supports enums, validated at application level,
   exactly as `positionPoint` is today.

### Where the classes live

Schemas are authored once and generate both languages, so only the YAML is written by hand.

| Artefact | Path | Written by |
|---|---|---|
| Schema source | `schemas/execution.yaml`, `schemas/execution_bust.yaml`, `schemas/corp_action.yaml`, and one per lifecycle type | hand, reviewed field by field |
| Generated Java datum | `core/java/src/main/java/com/inventzia/pulse/finance/schemas/Execution.java` and siblings | `./regen.sh` |
| Generated Python datum | `src/inventzia/pulse/finance/schemas/execution.py` and siblings | `./regen.sh` |
| SPI registration | `core/java/.../schemas/FinanceDatumTypeProvider.java` and `src/inventzia/pulse/finance/schemas/provider.py` | `./regen.sh`, both regenerated as types are added |
| Java service entry | `core/java/src/main/resources/META-INF/services/…DatumTypeProvider` | already present, unchanged |
| Shared-field-block test | `core/java/src/test/java/com/inventzia/pulse/finance/schemas/TradeMessageContractTest.java` | hand |
| Accounting entry points | `core/java/.../position/PositionTracker.java` | hand, existing class |
| The adapter that turns an `Execution` into a kernel call | `core/java/.../position/PositionManagerActor.java` | hand, does not exist yet |
| Order lifecycle state machine | new package `core/java/.../ordermanagement/` | hand, not started |
| Shared cross-language fixtures | `tests/fixtures/` beside `position_accounting.json` | hand |

Two placement notes.

**`schemas/` is flat, and grouping it has a consequence worth knowing first.** Both generators
discover schemas with `rglob("*.yaml")`, so subdirectories already work. What did not was
`regen.sh`'s own `have_schemas()` guard, which globbed one level: schemas kept only in
subdirectories generated correctly while the guard reported none, which turned `--check`'s
stale-output branch into a false failure advising the developer to **delete** the generated
bindings. Fixed by making the guard recursive, with the disagreement recorded in a comment so the
two discovery rules cannot drift apart again.

The consequence to settle before grouping anything: the generators **mirror the subdirectory into
the output package**, so `schemas/position/position.yaml` generates
`…finance.schemas.position.Position` rather than `…finance.schemas.Position`. That moves the Java
package, the Python module and therefore the class FQN, which the `TYPE_ID` namespace rule and the
type-universe fingerprint both observe. Grouping a dozen trade messages into
`schemas/orderflow/` is therefore a wire-visible decision, not a tidy-up, and it is cheapest now
while exactly one schema exists. pulse-data groups its own schemas this way
(`marketdata/`, `platform/`, `common/`), so the precedent is for grouping rather than against it.

**Order management is a new package, not an addition to `position`.** The dependency direction stays
one way: an order manager may read position state, and the accounting kernel must not learn about
orders. `PositionTracker` keeps importing only `java.math` and `java.util`, which is what lets the
arithmetic be proven against fixtures rather than inside a running engine.

### First review round

Agree the **common field block, Execution, Cost and `EventVoid`** together.
CorpAction and the quote type follow immediately. The lifecycle naming and identity contracts below
are agreed direction; individual field schemas and policies still receive review before generation.

### Agreed direction: favour inexpensive FIX compatibility before freezing the schemas

**Agreed design direction; field schemas remain to be reviewed.** The family-first, execution-first
sequence is adopted. Give inexpensive changes that preserve a future FIX mapping high weight now:
identities, request correlation, separate event and state meanings, explicit quantities and precise
timestamps are difficult to retrofit after journals contain real messages. Building a FIX session
engine or covering every FIX instrument and message is not a prerequisite for PositionState.

**FIX is a lifecycle reference, not a demand for one-to-one classes.** FIX distinguishes
`ExecType` (why a report was sent) from `OrdStatus` (the order's state). `ExecutionReport` carries
more than fills. Pending cancel/replace is not completion, and fills may arrive while either is
pending. Trade cancellation/correction references a prior execution; order cancellation concerns
the order. These distinctions should survive normalization into Pulse types.
Source: [FIX Trading Community, Trade specification, sections 3.1.2–3.1.8](https://www.fixtrading.org/wp-content/uploads/download-manager-files/FIX-Latest-Specification-Trade.pdf).
This is a design reference; an eventual adapter must declare the FIX version and counterparty
profile it supports. The cited PDF is dated August 2019, not a claim about the latest deployment.

**A worked instance of that principle: one void type, not a bust type and a correction type.** The
first version of this plan carried `ExecutionBust` and `ExecutionCorrection`, which is the FIX
shape (`ExecType` `TRADE_CANCEL` and `TRADE_CORRECT`) imported without being tested against our own
mechanism. Under replay with exclusion both do the same thing, mark an earlier event excluded and
replay, and only the substitution differs: nothing for a bust, different values for a correction.
Two types would therefore share almost every field and differ in one respect, which is the
duplication that left the old code with eleven message classes whose copy-pasted fields drifted,
and the same argument that made `Cost` one type rather than one per charge family. It is also a
correctness trap, since any handler that processes a bust must process a correction identically,
and two types let a subscriber take one and silently miss the other.

So a **correction is a bust plus a replacement fill**: `EventVoid` names the event being
invalidated, and the corrected version arrives as an ordinary `Execution` with its own event id.
That follows from decisions already taken rather than adding any. D4a already requires a new
immutable event id per message, so a corrected fill must be a new event regardless, since reusing
the original's id would have it deduplicated and discarded. It matches the supersession rule agreed
for corporate actions, where a revision is a new event naming the one it supersedes. And
`Execution` already carries every value field, exactly typed and tested, whereas a correction type
would restate them all and make "optional" mean two different things at once: absent because
unchanged, or absent because this is a bust.

The real risk is that a correction becomes two events where the venue sent one, so a partially
applied correction leaves the position short a fill. An optional `replacedByEventId` on the void
makes that detectable rather than silent: absent means no replacement is expected, present means
one is, and a monitor can flag a void whose replacement never arrived. Ordering needs no special
handling, because both land in the journal, replay applies them in order, and the exclusion set is
computed from the voids, so a replacement arriving before its void is harmless. Mapping stays at
the adapter, where the agreed design puts transport differences: `TRADE_CANCEL` becomes a void
alone, `TRADE_CORRECT` a void plus an `Execution`.

**The same argument once more, one level up: `EventVoid`, not `ExecutionVoid`.** Replay with
exclusion excludes **by event id, whatever type the event was**, so the operation is type-agnostic
and an execution-specific void would be a narrow wrapper around a general mechanism. A venue
reversing a *fee* is ordinary, and today it is unrepresentable: a negative `Cost` is a rebate the
kernel refuses, so the alternative would be a `CostVoid`, then a `CorpActionVoid`, which is exactly
the proliferation rejected above. One `EventVoid` covers fills, costs and corporate actions, and
the only thing given up is a field named for FIX `ExecRefID` in particular, which is an
adapter-level mapping in any case.

Being type-agnostic settles where it lives: **not** under `schemas/orderflow/`, which would name it
for one of the three families it serves, but under `schemas/common/`, following pulse-data's own
use of `common/` for cross-cutting types. The directory sets the package and so the `TYPE_ID`, so
this is a wire-visible choice rather than filing.

None of this makes a void applicable yet. No composition of the existing kernel entry points
reverses a fill that later fills have built on, because the allocation the busted fill performed
against the then-current exposure is not recoverable from the current state, and an opposite-side
trade manufactures new realized PnL rather than unwinding an allocation. So `EventVoid` is
defined now and bookable only once the journal supports replay with exclusion; until then an
arriving void is rejected into the durable quarantine and surfaced, never applied best-effort.

**Adopted family and naming.** Retain `Execution` as this document's name for a fill;
do not treat it as the equivalent of every FIX ExecutionReport. Prefer explicit names for the
other messages so applications need not interpret an ambiguous acknowledgement:

| Purpose | Pulse datum |
|---|---|
| Submit an order | `NewOrderRequest` |
| Final acceptance / rejection of submission | `OrderAccepted`, `OrderRejected` |
| Request cancellation / report its completion / reject the request | `CancelOrderRequest`, `OrderCancelled`, `CancelRejected` |
| Request modification / report its completion / reject the request | `ModifyOrderRequest`, `OrderModified`, `ModifyRejected` |
| New individual fill | `Execution` |
| Invalidate any earlier booked event, or correct it | `EventVoid` (one type for fills, costs and corporate actions; a correction is a void plus a replacement event) |
| Query / report current order state | `OrderStatusRequest`, `OrderStatusReport` |

Pending receipt, expiry, done-for-day, suspension and unsolicited restatement also need
representations. They may be explicit event types or carefully specified status notifications;
choose this before declaring the lifecycle complete. Done-for-day need not terminate a multi-day
order. `OrderCancelled` must accommodate an unsolicited cancellation with no local request id.
Mass cancel and mass status can follow, retaining the old trader-/firm-wide cancellation intent.
`OrderGiveup` should become a local uncertain-outcome notification if retained: a timeout does not
prove rejection or cancellation and must not authorize an automatic duplicate submission.

**Identity is the highest-value early change.** The proposed internal-to-FIX mapping is
an adapter contract, not an instruction to use external ids as globally unique Pulse ids:

| Pulse concept | FIX correspondence to preserve |
|---|---|
| Stable internal `orderId` | Application identity spanning the replacement chain |
| Client request/version id | `ClOrdID` (11) |
| Previous accepted client order/version reference | `OrigClOrdID` (41) |
| Venue/broker order alias | `OrderID` (37), scoped by its issuing source |
| Source execution/report identity | `ExecID` (17) |
| Reference for bust/correction | `ExecRefID` (19) |

Each new/cancel/modify request gets an explicit request identity, and responses identify
what they answer. The legacy cancel response carries `requestId`, but modify and reject responses
do not provide the same explicit correlation. Do not resolve a reply against whichever request
happens to be pending when it arrives. Retain accepted and pending order versions separately so a
fill during modification still resolves against the effective terms. Persist external-id mappings
and pending requests in Order Manager recovery state, independently of Position Manager state.

Keep `eventId` separate from these business identities. It identifies an immutable
logical event, and transport retransmission must preserve it. A fresh UUID on every received copy
would defeat position deduplication. Define the source/account/session-or-business-day scope needed
by each adapter to normalize external identities. A changed payload under an already-seen identity
is a conflict to report, not an ordinary duplicate to discard. Transport sequence numbers and the
position journal offset have different jobs and must not become interchangeable identities.

**Identity composition rule: no kernel change.** `PositionTracker` receives one flat String
`eventId`. The adapter composes it deterministically from a versioned tuple such as
`("pulse-event-v1", sourceNamespace, issuingScope, messageKind, sourceEventId)` using an
unambiguous canonical encoding (for example a compact JSON array of strings), never unescaped
separator concatenation. `issuingScope` includes the account, business day or source epoch where
needed by that source's uniqueness contract. The adapter specifies the exact tuple and stores its
components for audit. For a fill, the source event identity is the scoped execution/report identity;
for a fee or correction, it is that distinct message's identity. References use the same scoped
encoding, not a bare ExecID. A retransmission preserves the original scope and resulting eventId:
never stamp today's date or the current connection id onto yesterday's resent execution. Missing
scope is unresolved identity, not permission to guess. Test delimiter collisions, source/account
collisions, day rollover and cross-session redelivery. The kernel's String API and shared id set
remain unchanged.

**Durable quarantine precedes booking.** Unknown local order and unresolved accounting identity
are different conditions. Book an external fill only once its instrument, complete InstrumentSpec
(multiplier, currency and quantity scale), and strategy/portfolio attribution are resolved and
validated. Otherwise retain it in a durable quarantine with source identity, original payload,
reason and provenance; no provisional tracker and no provisional accounting mutation. Journal
receipt and resolution/release decisions so a restart cannot lose held executions or release one
twice. Quarantine deduplication records receipt separately from the kernel's applied-id set: held
is not applied. Record the exact resolved InstrumentSpec and allocation used, so replay does not
consult changing reference data. Ingestion and accounting application need distinct progress
markers; a later resolved fill becomes an explicit release into application order, not a rewrite
of an earlier applied checkpoint. The journal implementation must define this before enabling
quarantine recovery. Resolution may uncover a late pre-corporate-action execution; use the explicit
conversion/rejection policy rather than silently booking it on today's terms.

**Terms and quantities should have independent meanings.** Separate `orderType` from
`timeInForce`; the old constants put IOC beside market and limit. Carry limit and stop prices only
when applicable, with explicit absence rather than zero or NaN. Specify modify quantity as the new
total order quantity, including quantities already executed, and handle a fill racing the request
without silently converting the request into a remaining-quantity instruction. Carry per-fill
quantity separately from optional cumulative/leaves quantities. Prices and money remain decimal;
whole-unit int64 quantities remain the deliberate v1 limit, so adapters must reject unsupported
fractional quantities rather than truncate them. Closed string codes need validation while the
generator lacks enum support. Keep structured rejection codes as well as human-readable text.

**Time and attribution must survive an adapter.** Preserve business execution time and
source timestamp precision separately from the timestamp chosen for Pulse dispatch. Document that
choice, particularly for late reports; do not silently equate execution, reception and dispatch
times. Preserve the requested destination and actual execution venue separately, as the old Fill
already did. Include account/source identity and explicit strategy/portfolio attribution, or a
durable allocation reference resolved before accounting. Missing attribution goes to a visible
reconciliation path rather than being guessed from the current topic or order cache. An unknown
local order is not sufficient reason to drop a real fill.

**Requests, facts and state are separate artifacts.** The legacy Order contains requested
terms alongside filled size, cancelled size and mutable status. Port the request as an immutable
datum; let the Order Manager own evolving state and publish an `OrderState` view when needed.
Position accounting must not depend on an order having been acknowledged first. Receiving a
status report with cumulative filled quantity is not permission to book that quantity again.

**Costs and corrections are accounting inputs too.** Include a standalone **`Cost`** event in the
first review round for charges arriving after execution, with an event id, amount, currency and
execution/order reference where available. Define whether an execution embeds an authoritative cost
or merely an estimate, and how a later `Cost` replaces or supplements it; otherwise both paths can
charge it. `applyFee(amount, eventId)` already supplies mandatory-id deduplication; use the
currency-checked entry point when mapping an external charge. No new kernel primitive is needed for
a positive cost in the accounting currency. Rebates, refunds and cost corrections still need an
explicit policy. Unknown costs are absent, not zero.

**`Cost`, not `FeeCharged`, deliberately.** The event carries any charge against the account, a
commission being only the commonest: exchange and clearing fees, regulatory levies, borrow and
financing charges, custody and settlement costs. A narrow name would have invited a second
near-identical datum per charge family, which is how the old code ended up with eleven overlapping
message classes. A free-text **`explanation`** field says what a given charge is. (Spelled
`explanation`; a wire field name is permanent and crosses both languages, so it is worth spelling
conventionally.)

**One consequence of the broader name needs settling in the same review.** Free text is not
routable: the manager cannot read `explanation` to decide which kernel entry point to call, and the
three candidates are not interchangeable, since `applyFee` reduces cash and accumulates
`cumulativeFees`, `applyExternalCashFlow` keeps an amount out of PnL entirely, and
`applyBasisAdjustment` moves cost basis. Recommendation: **`Cost` is defined as the first of those**,
an amount that reduces cash and accumulates in `cumulativeFees`, with `explanation` purely
descriptive. Anything that is economically not a cost against PnL is then a different event rather
than a `Cost` with an unusual explanation. If per-kind analytics are wanted later, a closed
`costType` string code can be added beside the free text, validated at application level as
`positionPoint` is; what must not happen is routing decided by parsing prose.

**Slippage stays derived, and corrections are not reverse trades.** Keep slippage as derived
analytics rather than automatically booking it as cash; this also removes the old `Fill`'s
`Double.NaN` slippage sentinel. A bust or correction is not generally an opposite-side trade, since
subsequent trades may already have changed cost basis and realized PnL. Specify recomputation or
another proven correction policy, preserving original and corrective events in the journal. Do not
ship a bust schema while implying that the existing kernel can already apply it safely.

**Keep transport-specific work at the boundary.** A future FIX adapter should own session
logon, sequence recovery/resend, heartbeats, dialect validation and mappings into these domain
messages. Preserve raw source messages and their correlation to normalized events for audit and
debugging without putting a generic FIX-tag dictionary into every finance datum. This keeps flat,
generated cross-language schemas useful while leaving an explicit extension path for broker fields.
Unsupported semantics must be rejected or surfaced for reconciliation, never silently discarded.

**Acceptance scenarios should pin the lifecycle, not just serialization.** Before an order
adapter is considered usable, exercise: partial then final fill; fill before local acknowledgement;
fill during pending cancel/modify; rejected modification leaving accepted terms unchanged;
unsolicited cancellation/expiry; retransmission with no second booking; a conflicting duplicate;
reconnect status reconciliation without phantom trades; and a correction/bust after later fills.
Round-trip exact decimals and every correlation field through both generated languages. Add
source-message-to-Pulse mapping fixtures when the first FIX dialect is selected; implementers can
then change transport code without changing the domain interpretation unnoticed.

**Next field-level agreement.** Review the identity/common-field block, `Execution`,
standalone costs, and `EventVoid` first. Agree the remaining order lifecycle family
at the same time but implement it independently of the position kernel. For the first usable
PositionState slice, connect executions, explicitly scoped corporate actions and quotes to the
manager. Quotes change valuation, not booked cost: define bid/ask/mid/last selection, freshness and
unavailable-mark behaviour, and retain the valuation inputs if published mark-to-market results
must be reproducible. This provides a concrete route to live records without making the entire
Order Manager or FIX stack a prerequisite.
