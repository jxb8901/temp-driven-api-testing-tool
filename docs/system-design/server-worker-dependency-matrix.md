<!-- att-doc-status: current release=4.6.2 -->

# Server versus Worker dependency matrix

Issue [#435](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/435) establishes an explicit packaging boundary between the ATT Server control-plane WAR and the matching Local/Worker execution runtime. A smaller WAR is a consequence of removing proven duplication and later Worker-only dependencies; it is not a reason to drop classes the Server still needs in-process.

## Packaging layout

| Location | Contents | Classloader |
|---|---|---|
| `WEB-INF/lib/att-server-<version>.jar` | Combined Server application: Server classes plus unpacked `att-engine`, `att-security`, `att-server-api`, and `att-web` | Tomcat webapp |
| `WEB-INF/lib/*.jar` (third-party) | Server runtime dependencies required by the combined application (Jackson, SnakeYAML, H2, Jsoup, JSch, Engine transitives still used in-process) | Tomcat webapp |
| `$ATT_HOME/lib/att-local-<version>.jar` | Combined Local/Worker runtime (CLI, Engine, Worker, Security, Remote, Server API) | Isolated Worker JVM |
| `$ATT_HOME/lib/*.jar` | Matching Local third-party jars | Isolated Worker JVM |

Standalone `att-engine`, `att-security`, `att-server-api`, and `att-web` JARs are **not** shipped beside the combined application JAR. `tools/check_server_war_inventory.py` enforces that contract, a measured WAR size budget, and a duplicate-class/resource inventory with reviewed exceptions in `tools/war-inventory-exceptions.json`.

Workers never load `WEB-INF/lib`. `WorkerRuntimeClasspath` builds the Worker classpath from `ATT_HOME/lib` and verifies product version, build commit, and Schema Registry identity against the Server.

## Phase 1 (implemented)

- Baseline WAR inventory confirmed every Engine class/resource was already present inside `att-server-<version>.jar`. Content hashes matched for all Engine members except two rewritten module metadata files ([Engine coverage exceptions](#engine-coverage-exceptions)).
- `att-server` WAR packaging excludes `WEB-INF/lib/att-engine-*.jar` using the same pattern already applied to Security, Server API, and Web.
- CI/`build.sh` run the WAR inventory gate. The measured budget is independent of the 35 MB Local/Server **tar.gz** archive gate.
- The Server runtime dependency tree is emitted by a pinned `maven-dependency-plugin` execution bound to `att-server`'s `package` phase in the same reactor that builds the WAR.

### Engine coverage exceptions

Current-build Engine member/hash coverage compares the standalone `att-engine` JAR produced by the reactor against the combined application JAR. Two metadata files are reviewed exceptions because Maven rewrites them per assembled module:

| Entry | Why content may differ |
|---|---|
| `META-INF/MANIFEST.MF` | Archiver/`Created-By` and related headers differ per JAR |
| `att-build.properties` | Filtered `att.buildTime` (and related) values are module-specific |

These exceptions are not license to drop Engine classes, schemas, SPI descriptors or other resources.

### Measured WAR sizes

Historical before/after sizes below come from a local rebuild of packaging on top of master tip `428245ca` (PR #434 merge) immediately before and after the Phase 1 `packagingExcludes` change. They are not a CI baseline artifact and are not recomputed on every CI run. Current-build Engine coverage in `target/server-war-inventory.json` proves deduplication for the assembled head under test.

| Metric | Before (duplicated Engine JAR) | After (Phase 1) |
|---|---:|---:|
| `att-server-4.6.1.war` | 29,500,749 bytes (~28.13 MiB) | 27,736,520 bytes (~26.45 MiB) |
| Standalone `att-engine-4.6.1.jar` in `WEB-INF/lib` | 1,764,206 bytes compressed | absent |
| Duplicate Engine classes vs combined jar | 626 | 0 |
| Enforced WAR budget | — | 28,500,000 bytes |

Total deployed footprint (Local `ATT_HOME` + Server WAR) is separate: Workers continue to use the matching Local archive. Removing the WAR-side Engine JAR copy does not remove Engine from `lib/att-local-<version>.jar`.

### Phase 3 POI removal measurement

The same reactor package command rebuilt the exact Phase 2 PR head and the Phase 3 head with tests skipped. Moving Excel/Native selection and selected source-closure work to the matching Local Worker allowed the Server WAR to drop Apache POI and its transitives:

| Metric | Phase 2 baseline (`994f1239c373`) | Phase 3 current PR code |
|---|---:|---:|
| `att-server-4.6.1.war` | 26,512,751 bytes | approximately 10.14 MB |
| Embedded third-party JARs | 23 | 11 |
| Difference | — | approximately 16.38 MB smaller (61.8%) |

The baseline and current inventories both passed the same WAR gate. These local same-reactor measurements used the same Maven package command; the exact current-head size and build identity are recorded in the inventory JSON and hosted CI artifact. The filenames and byte counts above are historical measurements from the 4.6.1 release line, not measurements of the 4.6.2 release artifacts.

## Current Server runtime dependency posture

Keep these dependencies on the WAR classpath while Server uses them in-process (direct imports, SPI, validation, or persistence paths):

| Dependency | Why Server still needs it |
|---|---|
| `att-engine` (unpacked into the combined jar) | Shared Engine classes used by Server framework/config handling and business-metric integration; inspection-heavy validation and execution selection run in the matching Local Worker |
| Jackson / SnakeYAML / JSON Schema Validator | REST payloads, YAML config, schema validation |
| H2 | Server persistence |
| Jsoup | HTML report/preview helpers used by Server surfaces |
| JSch | SSH-backed SUT business-metric Package Tools use the Java fallback when local OpenSSH is unavailable |

### Worker-only dependencies excluded in Phase 2

These are declared on Engine for CLI/Worker execution but are excluded from the Server runtime graph and actual WAR:

| Dependency | Worker-side use |
|---|---|
| HikariCP | Used by `att.load.HikariDbPool` for Worker LOAD database helpers |
| Apache HttpClient 4 | Used by Engine `HttpHelperExecutor` for Worker helper I/O; `SutMetricsService` uses Java 17 `java.net.http.HttpClient` |
| IBM MQ all-client | The optional MQ adapter is a Worker execution path and loads vendor classes reflectively |

### Worker-only dependencies excluded in Phase 3

| Dependency | Worker-side use |
|---|---|
| Apache POI (`poi`, `poi-ooxml` and transitives) | Excel/Native case selection, workbook loading, and selected execution closure resolution |

## Worker-only execution runtime

Execution of RUN/DEBUG/LOAD Jobs, their Tool commands and Helper I/O against live systems, and OS-enforced source snapshots run in Worker JVMs under `ATT_HOME/lib`. Server-hosted SUT business-metric calls are an exception: they execute the configured Package Tool in the Server process, so an SSH-backed metric call may use the retained JSch fallback. Optional IBM MQ remains a Local/Worker packaging concern (`ibm-mq` profile), not a Server WAR dependency.

## Phase 2 (implemented)

- `att-server/pom.xml` excludes HikariCP, Apache HttpClient 4 and the optional IBM MQ client from its `att-engine` runtime dependency. JSch remains on the Server runtime classpath for SSH-backed business-metric Package Tools. The Engine, CLI and Worker module dependency declarations remain unchanged, so the Local/Worker runtime keeps its execution dependencies.
- The Server still keeps Engine classes in the combined application JAR for its remaining framework/config and business-metric integration. LOAD execution, source candidate validation, selected execution closure capture and source inspection run through the matching Local Worker. The runtime dependency tree remains the source of truth for retained transitives.
- The Server runtime graph excludes HikariCP, Apache HttpClient 4 and IBM MQ. The excluded Hikari pool, HTTP helper executor and MQ helper executor are wired through Engine `LoadRunResources` for Worker LOAD execution; Server-side SUT business-metric calls instead use `DbHelperExecutor` and `ToolInvoker`. Those Package Tool calls can run `SshCommandRunner` and require JSch when local OpenSSH is unavailable. Server-side SUT metrics HTTP sources use Java 17 `java.net.http.HttpClient`; Server LOAD scenarios are parsed/validated and their load execution is delegated to Workers.
- `tools/check_server_war_inventory.py` checks both the Server runtime dependency tree and actual `WEB-INF/lib` entries for HikariCP, Apache HttpClient 4 and IBM MQ. This catches re-entry through another transitive path or a manually copied JAR. JSch is reported as a retained Server dependency and is not forbidden.

## Phase 3 (implemented incrementally)

- Server execution-source closure capture now runs as a bounded internal operation on the matching Local Worker. The Worker resolves Excel/Native selections, effective dependencies, and compiled File Expression plans from the pinned Package/Config snapshot; Server checks the returned Package, Manifest, effective-config, Engine-schema, and execution-revision identities before accepting the closure.
- Whole-Package candidate validation and Config-impact candidate/effective resolution use the same inspection queue and Worker build. Candidate validation retains whole-Package semantics; accepted execution closure remains limited to the selected roots. Testcase snapshot generation also runs in the Worker and uses a bounded artifact handoff. Config-impact orchestration still compares safe fingerprints in the Server process, and business-metric Tools still execute there.
- Inspection scheduling keeps the existing queue capacity, timeout, cancellation and Worker lifecycle controls. Large compiled-plan bytes travel through a private, size-limited sidecar with SHA-256 checks; JSON-lines responses carry only bounded metadata.
- The 256 MiB aggregate transfer budget is Server-side weighted accounting for admitted artifact handoffs: JSON bytes are charged at 3× as an estimate of decoded object cost. It is not a hard JVM heap or shared-disk limit because the Worker writes its sidecar before the Server reserves transfer capacity. Representative concurrent admission and multi-Package/multi-environment Config-impact measurements, plus cancellation and temporary-directory cleanup through the Server boundary, remain acceptance work tracked in #435.
- Apache POI is removed from the Server runtime dependency graph and WAR. Server integration fixtures retain POI only in test scope; the packaged-WAR test asserts POI is absent from the WAR and present in the matching Local runtime.
- Remaining Server-side Engine integration paths and phase-3 acceptance evidence are tracked in issue #435; this incremental change does not claim the complete issue acceptance matrix is finished.

## Non-goals

- No Tomcat common/shared classloader injection of `ATT_HOME/lib`.
- No test-scope packaging tricks or container-shared libraries to hide missing Server classes.
- No weakening of immutable source protections, schema identity checks, or Local CLI/Worker Java 8 compatibility.
- No arbitrary size target (for example 10 MB) until remaining required dependencies are measured.

## Verification

```sh
# Same reactor that packages the WAR also writes att-server/target/server-dependency-tree.txt
mvn -pl att-server -am package
python3 tools/check_server_war_inventory.py att-server/target/att-server-*.war \
  --report target/server-war-inventory.json \
  --engine-jar att-engine/target/att-engine-*.jar \
  --dependency-tree att-server/target/server-dependency-tree.txt
python3 -m unittest discover -s tools -p test_server_war_inventory.py
```

`build.sh` copies the reactor-produced tree to `target/server-dependency-tree.txt` and writes `target/server-war-inventory.json` with build identity, full WAR entry list, Engine member/hash coverage, distribution sizes and the Server dependency tree. CI uploads that report (and both tree paths) as the `server-war-inventory-*` artifact on success and failure.

Preserve packaged WAR Failsafe coverage in `ServerWarUiIT`, including the [#434](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/434) selected-closure and locator-pin regressions. The inventory gate also forbids POI core and OOXML artifacts in the Server runtime dependency tree and actual WAR.
