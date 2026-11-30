<!-- att-doc-status: current release=4.6.1 -->

# Server versus Worker dependency matrix

Issue [#435](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/435) establishes an explicit packaging boundary between the ATT Server control-plane WAR and the matching Local/Worker execution runtime. A smaller WAR is a consequence of removing proven duplication and later Worker-only dependencies; it is not a reason to drop classes the Server still needs in-process.

## Packaging layout

| Location | Contents | Classloader |
|---|---|---|
| `WEB-INF/lib/att-server-<version>.jar` | Combined Server application: Server classes plus unpacked `att-engine`, `att-security`, `att-server-api`, and `att-web` | Tomcat webapp |
| `WEB-INF/lib/*.jar` (third-party) | Server runtime dependencies required by the combined application (Jackson, SnakeYAML, H2, Jsoup, Apache POI, Engine transitives still used in-process) | Tomcat webapp |
| `$ATT_HOME/lib/att-local-<version>.jar` | Combined Local/Worker runtime (CLI, Engine, Worker, Security, Remote, Server API) | Isolated Worker JVM |
| `$ATT_HOME/lib/*.jar` | Matching Local third-party jars | Isolated Worker JVM |

Standalone `att-engine`, `att-security`, `att-server-api`, and `att-web` JARs are **not** shipped beside the combined application JAR. `tools/check_server_war_inventory.py` enforces that contract, a measured WAR size budget, and a duplicate-class/resource inventory with reviewed exceptions in `tools/war-inventory-exceptions.json`.

Workers never load `WEB-INF/lib`. `WorkerRuntimeClasspath` builds the Worker classpath from `ATT_HOME/lib` and verifies product version, build commit, and Schema Registry identity against the Server.

## Phase 1 (implemented)

- Baseline WAR inventory confirmed every Engine class/resource was already present inside `att-server-<version>.jar`; only `META-INF/MANIFEST.MF` differed.
- `att-server` WAR packaging excludes `WEB-INF/lib/att-engine-*.jar` using the same pattern already applied to Security, Server API, and Web.
- CI/`build.sh` run the WAR inventory gate. The measured budget is independent of the 35 MB Local/Server **tar.gz** archive gate.

### Measured WAR sizes (4.6.1, commit-local rebuild)

| Metric | Before (duplicated Engine JAR) | After (Phase 1) |
|---|---:|---:|
| `att-server-4.6.1.war` | 29,500,749 bytes (~28.13 MiB) | 27,736,520 bytes (~26.45 MiB) |
| Standalone `att-engine-4.6.1.jar` in `WEB-INF/lib` | 1,764,206 bytes compressed | absent |
| Duplicate Engine classes vs combined jar | 626 | 0 |
| Enforced WAR budget | — | 28,500,000 bytes |

Total deployed footprint (Local `ATT_HOME` + Server WAR) is separate: Workers continue to use the matching Local archive. Removing the WAR-side Engine JAR copy does not remove Engine from `lib/att-local-<version>.jar`.

## Current Server runtime dependency posture

Keep on the WAR classpath while Server still uses them in-process (direct imports, SPI, Excel indexing, validation, or Helper/metrics paths):

| Dependency | Why Server still needs it |
|---|---|
| `att-engine` (unpacked into the combined jar) | Source candidate validation, Excel/Native selection, effective configuration, File Expression closure, business metrics, Load validation |
| Apache POI (`poi` / `poi-ooxml` + required transitives) | Job source-provenance and Package resource indexing (`DataFormatter`) — retained after [#433](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/433) |
| Jackson / SnakeYAML / JSON Schema Validator | REST payloads, YAML config, schema validation |
| H2 | Server persistence |
| Jsoup | HTML report/preview helpers used by Server surfaces |
| HikariCP, Apache HttpClient, JSch | Still arrive transitively through Engine; treat as **Phase 2 candidates**, not pre-approved removals |

## Worker-only execution runtime

Execution of RUN/DEBUG/LOAD Jobs, Tool commands, Helper I/O against live systems, and OS-enforced source snapshots run in Worker JVMs under `ATT_HOME/lib`. Optional IBM MQ remains a Local/Worker packaging concern (`ibm-mq` profile), not a Server WAR dependency.

## Phase 2 / Phase 3 (not in this change)

1. Map actual Server usage of JSch, HikariCP, HttpClient and other Engine transitives (including reflection, SPI, scheduled jobs and error paths).
2. Move proven Worker-only dependencies off the WAR only with explicit Maven contracts and packaged-WAR regression evidence.
3. Prefer delegating Engine-heavy control-plane operations through the existing inspection/Worker protocol rather than maintaining a second parser in the Server.
4. Once no Server path requires POI/Excel or another heavy dependency, remove it from the WAR graph and re-measure.

## Non-goals

- No Tomcat common/shared classloader injection of `ATT_HOME/lib`.
- No test-scope packaging tricks or container-shared libraries to hide missing Server classes.
- No weakening of immutable source protections, schema identity checks, or Local CLI/Worker Java 8 compatibility.
- No arbitrary size target (for example 10 MB) until remaining required dependencies are measured.

## Verification

```sh
mvn -pl att-server -am package
mvn -pl att-server dependency:tree -DoutputFile=target/server-dependency-tree.txt
python3 tools/check_server_war_inventory.py att-server/target/att-server-*.war \
  --report target/server-war-inventory.json \
  --engine-jar att-engine/target/att-engine-*.jar \
  --dependency-tree target/server-dependency-tree.txt
python3 -m unittest discover -s tools -p test_server_war_inventory.py
```

`build.sh` writes `target/server-war-inventory.json` with build identity, full WAR entry list, Engine member/hash coverage, distribution sizes and the Server dependency tree. CI uploads that report (and the dependency tree) as the `server-war-inventory-*` artifact on success and failure.

Preserve packaged WAR Failsafe coverage in `ServerWarUiIT`, including the [#434](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/434) selected-closure and locator-pin regressions.
