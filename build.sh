#!/usr/bin/env sh
# Author: Jeffrey + ChatGPT
set -eu
ROOT_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
if [ "${1:-}" = "clean" ]; then
  rm -rf "$ROOT_DIR/target" "$ROOT_DIR/dist" "$ROOT_DIR/att-security/target" "$ROOT_DIR/att-engine/target" "$ROOT_DIR/att-cli/target" "$ROOT_DIR/att-worker/target" "$ROOT_DIR/att-web/target" "$ROOT_DIR/att-server/target" "$ROOT_DIR/att-dist/target"
  exit 0
fi

# Portable phase timings, including the phase that fails under set -e.
# Report to stderr so stdout remains only the release archive paths.
BUILD_STARTED_AT="$(date +%s)"
BUILD_PHASE_STARTED_AT="$BUILD_STARTED_AT"
BUILD_PHASE_NAME="Preflight"
build_failure_hint() {
  case "$1" in
    "Maven clean verify")
      cat >&2 <<EOF
[ATT BUILD] Maven reactor failed. The module marked FAILURE above is the failing one;
[ATT BUILD] inspect the first ERROR or exception after it, not the summary at the end.
[ATT BUILD] If that module is ATT Web UI, the final "npm test failed" line is only a
[ATT BUILD] reactor summary, not the Vitest stack trace. Rerun only the web module:
[ATT BUILD]   cd att-web/frontend && npm ci && npm test -- --reporter=verbose
[ATT BUILD]   mvn -B -ntp -U -T "${ATT_MAVEN_THREADS:-1C}" -pl att-web -am clean verify
[ATT BUILD] Rerun a single failed module, or use the resource-light full package build:
[ATT BUILD]   ATT_MAVEN_THREADS=1 ATT_CI_SKIP_COVERED_TESTS=true ./build.sh
[ATT BUILD] ATT_CI_SKIP_COVERED_TESTS skips tests only; compilation, typecheck,
[ATT BUILD] Vite build, bundle budget, archives, schema/package checks and smoke tests still run.
EOF
      ;;
    "Archive checks, repack and smoke tests")
      cat >&2 <<'EOF'
[ATT BUILD] Release archive or packaged smoke validation failed. Inspect the reported
[ATT BUILD] archive path and the extracted tree under target/release before rerunning ./build.sh.
EOF
      ;;
  esac
}
build_timer_next() {
  now="$(date +%s)"
  printf '[ATT BUILD TIME] %s: %ss\n' "$BUILD_PHASE_NAME" "$((now - BUILD_PHASE_STARTED_AT))" >&2
  BUILD_PHASE_NAME="$1"
  BUILD_PHASE_STARTED_AT="$now"
}
build_timer_finish() {
  status=$?
  now="$(date +%s)"
  printf '[ATT BUILD TIME] %s: %ss%s\n' "$BUILD_PHASE_NAME" "$((now - BUILD_PHASE_STARTED_AT))" "$([ "$status" -eq 0 ] && printf '' || printf ' (FAILED)')" >&2
  printf '[ATT BUILD TIME] Total: %ss (exit %s)\n' "$((now - BUILD_STARTED_AT))" "$status" >&2
  if [ "$status" -ne 0 ]; then
    build_failure_hint "$BUILD_PHASE_NAME"
  fi
}
trap 'build_timer_finish' 0
for required in pom.xml att-security/pom.xml att-security/src/main/java att-engine/pom.xml att-engine/src/main/java att-cli/pom.xml att-cli/src/main/java att-worker/pom.xml att-worker/src/main/java att-web/pom.xml att-web/frontend/index.html att-server/pom.xml att-dist/pom.xml att-dist/src/assembly/local.xml att-dist/src/assembly/server.xml att-server/src/assembly/server-app.xml att-dist/src/release/local/RELEASE_MANIFEST.txt att-dist/src/release/server/RELEASE_MANIFEST.txt config/config.yaml schemas/catalog.yaml packages/default/flows packages/default/tools packages/default/testcase tools att.sh att.bat README.md CHANGELOG.md docs/server-deployment.md docs/server-deployment.zh.md docs/att-server-web-ui.md docs/att-server-web-ui.zh.md; do
  if [ ! -e "$ROOT_DIR/$required" ]; then echo "Missing required package path: $ROOT_DIR/$required" >&2; exit 2; fi
done
VERSION="$(sed -n 's:.*<version>\([^<]*\)</version>.*:\1:p' "$ROOT_DIR/pom.xml" | head -n 1)"
case "$VERSION" in ""|*-SNAPSHOT) echo "Release build requires a non-SNAPSHOT Maven project version" >&2; exit 2 ;; esac
LOCAL_PACKAGE_NAME="att-${VERSION}-local"
SERVER_PACKAGE_NAME="att-${VERSION}-server"
SOURCE_PACKAGE_NAME="att-${VERSION}-src"
DIST_DIR="$ROOT_DIR/dist/releases"
LOCAL_WORK="$ROOT_DIR/target/release/local"
SERVER_WORK="$ROOT_DIR/target/release/server"
LOCAL_ARCHIVE="$ROOT_DIR/att-dist/target/$LOCAL_PACKAGE_NAME.tar.gz"
SERVER_ARCHIVE="$ROOT_DIR/att-dist/target/$SERVER_PACKAGE_NAME.tar.gz"
SOURCE_ARCHIVE="$ROOT_DIR/att-dist/target/$SOURCE_PACKAGE_NAME.tar.gz"
# Server WAR ships Apache POI (+ ooxml transitives) for Job source-provenance Excel indexing (#433).
MAX_BINARY_PACKAGE_BYTES=35000000
for command in mvn python3 tar; do
  if ! command -v "$command" >/dev/null 2>&1; then echo "$command is required to execute the ATT release gate" >&2; exit 2; fi
done
GIT_COMMIT="$(git -C "$ROOT_DIR" rev-parse --short HEAD 2>/dev/null || echo unknown)"
ATT_MAVEN_THREADS="${ATT_MAVEN_THREADS:-1C}"
case "$ATT_MAVEN_THREADS" in
  [1-9]|[1-9][0-9]|[1-9][0-9][0-9]|[1-9]C|[1-9][0-9]C|[1-9][0-9][0-9]C) ;;
  *)
    echo "Invalid ATT_MAVEN_THREADS='$ATT_MAVEN_THREADS'. Use a positive integer (for example 1) or a core multiple (for example 1C)." >&2
    exit 2
    ;;
esac
printf '[ATT BUILD] Maven threads: %s\n' "$ATT_MAVEN_THREADS" >&2
build_timer_next "Reference manual"
(cd "$ROOT_DIR" && python3 tools/build_reference_manual.py)
set -- "-Datt.gitCommit=$GIT_COMMIT"
if [ "${ATT_CI_SKIP_COVERED_TESTS:-false}" = true ]; then
  set -- "$@" -Datt.skipJava8ModuleTests=true -Datt.skipFrontendUnitTests=true -Datt.skipServerUnitTests=true
fi
build_timer_next "Maven clean verify"
# Raise Central HTTP retries so parallel CI jobs that share Maven Central are less
# likely to fail the whole release gate on a transient 429 during plugin/metadata fetch.
(cd "$ROOT_DIR" && mvn -B -ntp -U -T "$ATT_MAVEN_THREADS" \
  -Daether.connector.http.retryHandler.count="${ATT_MAVEN_HTTP_RETRY_COUNT:-8}" \
  "$@" clean verify)
build_timer_next "Source launcher checks"
(cd "$ROOT_DIR" && ./scripts/verify-source-launcher.sh)
build_timer_next "Source package validation"
(cd "$ROOT_DIR" && ATT_HOME="$ROOT_DIR" ATT_PACKAGE_ROOT="$ROOT_DIR/packages/default" ORDERS_DB_USERNAME="${ORDERS_DB_USERNAME:-att-build-placeholder}" ORDERS_DB_PASSWORD="${ORDERS_DB_PASSWORD:-att-build-placeholder}" PAYMENT_MQ_USERNAME="${PAYMENT_MQ_USERNAME:-att-build-placeholder}" PAYMENT_MQ_PASSWORD="${PAYMENT_MQ_PASSWORD:-att-build-placeholder}" ./att.sh validate --package)
build_timer_next "Archive checks, repack and smoke tests"
for archive in "$LOCAL_ARCHIVE" "$SERVER_ARCHIVE" "$SOURCE_ARCHIVE"; do
  if [ ! -f "$archive" ]; then echo "Maven distribution assembly did not produce: $archive" >&2; exit 2; fi
done
SOURCE_ENTRIES="$(tar -tzf "$SOURCE_ARCHIVE")"
for required in config/config.yaml schemas/catalog.yaml packages/default/package.yaml packages/default/testcase packages/default/flows packages/default/tools; do
  case "$SOURCE_ENTRIES" in
    *"$SOURCE_PACKAGE_NAME/$required"*) ;;
    *) echo "Source archive is missing required path: $required" >&2; exit 2 ;;
  esac
done
if printf '%s\n' "$SOURCE_ENTRIES" | grep -E "^$SOURCE_PACKAGE_NAME/packages/default/(config|schemas)/" >/dev/null; then
  echo "Source archive still contains package-local runtime config or schema assets: $SOURCE_ARCHIVE" >&2; exit 2
fi
for archive in "$LOCAL_ARCHIVE" "$SOURCE_ARCHIVE"; do
  if tar -tzf "$archive" | grep -E '(^|/)node_modules(/|$)' >/dev/null; then
    echo "Release archive must not include build-time Node.js dependencies: $archive" >&2; exit 2
  fi
  if tar -tzf "$archive" | grep -E '(^|/)ui-acceptance/artifacts(/|$)' >/dev/null; then
    echo "Release archive must not include generated UI acceptance captures: $archive" >&2; exit 2
  fi
done
if tar -tzf "$LOCAL_ARCHIVE" | grep -E '(^|/)ui-acceptance(/|$)' >/dev/null; then
  echo "Local binary archive must not include the development-only UI acceptance harness" >&2; exit 2
fi
rm -rf "$ROOT_DIR/target/release"; mkdir -p "$LOCAL_WORK" "$SERVER_WORK" "$DIST_DIR"
tar -xzf "$LOCAL_ARCHIVE" -C "$LOCAL_WORK"
LOCAL_PACKAGE_DIR="$LOCAL_WORK/$LOCAL_PACKAGE_NAME"
LOCAL_PACKAGE_ROOT="$LOCAL_PACKAGE_DIR/packages/default"
for required in att.sh att.bat lib config/att-server.example.yaml config/config.yaml config/dbhelpers config/mqhelpers packages/default/package.yaml packages/default/testcase packages/default/flows packages/default/testdata packages/default/tools; do
  if [ ! -e "$LOCAL_PACKAGE_DIR/$required" ]; then echo "Local archive is missing required layout path: $required" >&2; exit 2; fi
done
for packaged in \
  packages/default/flows/payments/offline-authorize/flow.yaml \
  packages/default/flows/payments/offline-settle/flow.yaml \
  packages/default/testcase/payments/offline-authorize/testcase.yaml \
  packages/default/testcase/payments/offline-settle/testcase.yaml \
  packages/default/testdata/payments-offline-settle.xlsx \
  packages/legacy/package.yaml \
  packages/legacy/templates/PAYMENT_INVOKE/template.yaml \
  packages/legacy/templates/V3_FLOW_EXAMPLE/template.yaml \
  packages/legacy/testcase/payment_regression.xlsx \
  packages/legacy/testcase/payment2.xlsx \
  docs/guides/native-payments.md \
  docs/guides/native-payments.zh.md \
  docs/example-inventory.json \
  docs/maintenance/example-migration-matrix.md
do
  if [ ! -f "$LOCAL_PACKAGE_DIR/$packaged" ]; then echo "Local archive is missing packaged example file: $packaged" >&2; exit 2; fi
done
for packaged in \
  examples/legacy/sut-metrics/README.md \
  examples/legacy/sut-metrics/README.zh.md \
  examples/legacy/sut-metrics/source.json \
  examples/package-local-sut-metrics/packages/payments/package.yaml \
  examples/load/sut-metrics/v2/metric-source-db-wide-row.json \
  packages/default/testcase/payments/offline-settle/testcase.yaml \
  packages/legacy/package.yaml \
  packages/legacy/testcase/payment_regression.xlsx \
  docs/example-inventory.json
do
  case "$SOURCE_ENTRIES" in
    *"$SOURCE_PACKAGE_NAME/$packaged"*) ;;
    *) echo "Source archive is missing packaged example file: $packaged" >&2; exit 2 ;;
  esac
done
if printf '%s\n' "$SOURCE_ENTRIES" | grep -F "$SOURCE_PACKAGE_NAME/packages/default/testcase/payment_regression.xlsx" >/dev/null; then
  echo "Source archive still contains the relocated payment_regression workbook under packages/default" >&2; exit 2
fi
if [ -e "$LOCAL_PACKAGE_DIR/schemas" ]; then
  echo "Local archive must not install an ATT_HOME/schemas runtime source: $LOCAL_ARCHIVE" >&2; exit 2
fi
LOCAL_RUNTIME_JAR="$LOCAL_PACKAGE_DIR/lib/att-local-${VERSION}.jar"
if [ ! -f "$LOCAL_RUNTIME_JAR" ]; then
  echo "Local archive is missing its combined ATT runtime: lib/att-local-${VERSION}.jar" >&2; exit 2
fi
python3 - "$LOCAL_RUNTIME_JAR" "$ROOT_DIR/att-engine/src/main/resources/att-schemas" <<'PYZIP'
import collections
import pathlib
import sys
import zipfile

jar_path = pathlib.Path(sys.argv[1])
schema_source = pathlib.Path(sys.argv[2])
with zipfile.ZipFile(jar_path) as archive:
    names = archive.namelist()
    required = {"att-build.properties", "att/FrameworkRunner.class", "att/worker/WorkerMain.class"}
    missing = required.difference(names)
    if missing:
        raise SystemExit("Local runtime jar is incomplete: " + ", ".join(sorted(missing)))
    embedded_names = [name for name in names if name.startswith("att-schemas/") and not name.endswith("/")]
    duplicates = sorted(name for name, count in collections.Counter(embedded_names).items() if count != 1)
    expected = {
        "att-schemas/" + path.relative_to(schema_source).as_posix(): path.read_bytes()
        for path in schema_source.rglob("*") if path.is_file()
    }
    actual = {name: archive.read(name) for name in embedded_names}
    missing_schemas = sorted(set(expected).difference(actual))
    extra_schemas = sorted(set(actual).difference(expected))
    changed_schemas = sorted(name for name in set(expected).intersection(actual) if expected[name] != actual[name])
if duplicates or missing_schemas or extra_schemas or changed_schemas:
    details = []
    if duplicates: details.append("duplicate entries=" + ", ".join(duplicates[:10]))
    if missing_schemas: details.append("missing entries=" + ", ".join(missing_schemas[:10]))
    if extra_schemas: details.append("unexpected entries=" + ", ".join(extra_schemas[:10]))
    if changed_schemas: details.append("source/JAR bytes differ=" + ", ".join(changed_schemas[:10]))
    raise SystemExit("Local runtime schema registry does not match the Engine build: " + "; ".join(details))
PYZIP
if [ -e "$LOCAL_PACKAGE_DIR/config/att-server.yaml" ] || [ -e "$LOCAL_PACKAGE_ROOT/config/att-server.yaml" ] || [ -e "$LOCAL_PACKAGE_DIR/data" ]; then
  echo "Local archive must not contain an active Server config or Server data directory" >&2; exit 2
fi
mkdir -p "$LOCAL_PACKAGE_ROOT/output"
if tar -tzf "$LOCAL_ARCHIVE" | grep -F "server/att-server-${VERSION}.war" >/dev/null; then
  echo "Local package unexpectedly contains the Server WAR: $LOCAL_ARCHIVE" >&2; exit 2
fi

if [ -n "${IBM_MQ_JAR:-}" ]; then
  if [ ! -f "$IBM_MQ_JAR" ]; then echo "IBM_MQ_JAR does not point to a file: $IBM_MQ_JAR" >&2; exit 2; fi
  cp "$IBM_MQ_JAR" "$LOCAL_PACKAGE_DIR/lib/"
fi

# Repack the exact local tree delivered to users and smoke-test that archive.
rm -f "$LOCAL_ARCHIVE"
(cd "$LOCAL_WORK" && COPYFILE_DISABLE=1 tar --no-xattrs -czf "$LOCAL_ARCHIVE" "$LOCAL_PACKAGE_NAME")
rm -rf "$LOCAL_PACKAGE_DIR"
tar -xzf "$LOCAL_ARCHIVE" -C "$LOCAL_WORK"
LOCAL_PACKAGE_DIR="$LOCAL_WORK/$LOCAL_PACKAGE_NAME"

(
  cd "$LOCAL_PACKAGE_DIR"
  # The release smoke test must execute this extracted install, even when CI or
  # the caller has configured ATT_HOME for a separate Server test runtime.
  ATT_HOME="$LOCAL_PACKAGE_DIR"
  ATT_PACKAGE_ROOT="$LOCAL_PACKAGE_ROOT"
  ORDERS_DB_USERNAME="${ORDERS_DB_USERNAME:-att-build-placeholder}"
  ORDERS_DB_PASSWORD="${ORDERS_DB_PASSWORD:-att-build-placeholder}"
  PAYMENT_MQ_USERNAME="${PAYMENT_MQ_USERNAME:-att-build-placeholder}"
  PAYMENT_MQ_PASSWORD="${PAYMENT_MQ_PASSWORD:-att-build-placeholder}"
  export ATT_HOME ATT_PACKAGE_ROOT ORDERS_DB_USERNAME ORDERS_DB_PASSWORD PAYMENT_MQ_USERNAME PAYMENT_MQ_PASSWORD
  ./att.sh version | grep -Fx "ATT V$VERSION" >/dev/null
  ./att.sh help >/dev/null
  ./att.sh remote help >/dev/null
  ./att.sh debug >/dev/null
  ./att.sh load >/dev/null
  ./att.sh validate --package
)

tar -xzf "$SERVER_ARCHIVE" -C "$SERVER_WORK"
SERVER_PACKAGE_DIR="$SERVER_WORK/$SERVER_PACKAGE_NAME"
if [ ! -f "$SERVER_PACKAGE_DIR/server/att-server-${VERSION}.war" ]; then
  echo "Server package is missing its WAR: $SERVER_ARCHIVE" >&2; exit 2
fi

# Repack and re-extract the exact server tree before checking its final size.
rm -f "$SERVER_ARCHIVE"
(cd "$SERVER_WORK" && COPYFILE_DISABLE=1 tar --no-xattrs -czf "$SERVER_ARCHIVE" "$SERVER_PACKAGE_NAME")
rm -rf "$SERVER_PACKAGE_DIR"
tar -xzf "$SERVER_ARCHIVE" -C "$SERVER_WORK"
SERVER_PACKAGE_DIR="$SERVER_WORK/$SERVER_PACKAGE_NAME"
if [ ! -f "$SERVER_PACKAGE_DIR/server/att-server-${VERSION}.war" ]; then
  echo "Final Server package is missing its WAR: $SERVER_ARCHIVE" >&2; exit 2
fi

for archive in "$LOCAL_ARCHIVE" "$SERVER_ARCHIVE"; do
  archive_size=$(wc -c < "$archive" | tr -d '[:space:]')
  if [ "$archive_size" -ge "$MAX_BINARY_PACKAGE_BYTES" ]; then
    echo "Binary package must be smaller than 35 MB ($MAX_BINARY_PACKAGE_BYTES bytes): $archive ($archive_size bytes)" >&2; exit 2
  fi
  echo "Verified package size: $archive ($archive_size bytes)"
done

# Measured Server WAR budget and duplicate-class inventory (#435). Independent of the
# 35 MB Local/Server tar.gz gate above; do not raise that archive limit to hide WAR growth.
# The runtime dependency tree is produced by att-server's package-phase
# maven-dependency-plugin execution in the same reactor as the WAR.
SERVER_WAR="$SERVER_PACKAGE_DIR/server/att-server-${VERSION}.war"
ENGINE_JAR="$ROOT_DIR/att-engine/target/att-engine-${VERSION}.jar"
DEPENDENCY_TREE_SRC="$ROOT_DIR/att-server/target/server-dependency-tree.txt"
DEPENDENCY_TREE="$ROOT_DIR/target/server-dependency-tree.txt"
if [ ! -f "$DEPENDENCY_TREE_SRC" ]; then
  echo "Server runtime dependency tree was not produced during reactor packaging: $DEPENDENCY_TREE_SRC" >&2
  exit 2
fi
mkdir -p "$ROOT_DIR/target"
cp "$DEPENDENCY_TREE_SRC" "$DEPENDENCY_TREE"
python3 "$ROOT_DIR/tools/check_server_war_inventory.py" "$SERVER_WAR" \
  --report "$ROOT_DIR/target/server-war-inventory.json" \
  --engine-jar "$ENGINE_JAR" \
  --local-archive "$LOCAL_ARCHIVE" \
  --server-archive "$SERVER_ARCHIVE" \
  --dependency-tree "$DEPENDENCY_TREE"
python3 -m unittest discover -s "$ROOT_DIR/tools" -p test_server_war_inventory.py

python3 - "$LOCAL_ARCHIVE" "$SERVER_ARCHIVE" "$SOURCE_ARCHIVE" <<'PYTIME'
import sys
import tarfile

minimum_build_timestamp = 946684800  # 2000-01-01: release archives must carry a real build-era timestamp.
for archive_path in sys.argv[1:]:
    with tarfile.open(archive_path, "r:gz") as archive:
        entries = [entry for entry in archive.getmembers() if entry.name.rstrip("/") != entry.name.split("/", 1)[0]]
    stale = [entry.name for entry in entries if entry.mtime < minimum_build_timestamp]
    if stale:
        raise SystemExit("Release archive contains entries with unset/1980 timestamps: " + archive_path + ": " + ", ".join(stale[:10]))
PYTIME

build_timer_next "Release publication"
cp "$LOCAL_ARCHIVE" "$DIST_DIR/$LOCAL_PACKAGE_NAME.tar.gz"
cp "$SERVER_ARCHIVE" "$DIST_DIR/$SERVER_PACKAGE_NAME.tar.gz"
cp "$SOURCE_ARCHIVE" "$DIST_DIR/$SOURCE_PACKAGE_NAME.tar.gz"
echo "$DIST_DIR/$LOCAL_PACKAGE_NAME.tar.gz"
echo "$DIST_DIR/$SERVER_PACKAGE_NAME.tar.gz"
echo "$DIST_DIR/$SOURCE_PACKAGE_NAME.tar.gz"
