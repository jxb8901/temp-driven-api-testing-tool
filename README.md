# ATT 4.8.0-rc.1 — API and integration testing

ATT is a Package-oriented platform for functional API and integration testing and controlled Load testing. A Package groups Native Cases, Flows, Tools, Testdata and other business resources behind one registered root. Shared Runtime Configuration and Environment profiles bind those resources to SIT, UAT or another environment.

ATT supports Local execution, an optional ATT Server control plane, a browser Studio, and a versioned REST API. The Engine runs one functional RUN model across Native Case, Flow and Tool targets; Debug adds diagnostic detail to a RUN. LOAD uses separate workload pacing and evidence controls. VALIDATE checks configuration, Package resources and dependencies without business execution.

![ATT Studio dashboard showing configured Packages, recent Jobs, and Server status](docs/system-design/ui-shell-baseline/dashboard-1440-light.png)

*Illustrative Studio UI-shell baseline with sample Package and Job data; the version badge belongs to that screenshot baseline.*

## Quick Start

From the checkout root, set ATT_HOME to the unpacked Local candidate. Use the offline [manual migration example](docs/guides/migration-4.8.0.md).

~~~sh
export ATT_PACKAGE_ROOT="$PWD/examples/migrations/v4.8.0/native-package"
cfg="$PWD/examples/migrations/v4.8.0/runtime/config/config.yaml"
"$ATT_HOME/att.sh" validate flow migration.direct.v1 --config "$cfg" --env SIT --format json
"$ATT_HOME/att.sh" run suite testcase/hk/testcase.yaml --case migration.hk.HK01 --config "$cfg" --env SIT --format json
~~~

Open [Quick Start](docs/quick-start.md) for the full offline fixture, validation, execution, logs and assertions. The same guide is available in [繁體中文](docs/quick-start.zh.md).

## What ATT provides

- Package isolation and reusable authoring with Native Cases, Flows, Actions, Tools and Resources.
- Functional RUN and separate LOAD execution, with read-only VALIDATE.
- Shared Runtime Configuration, Environment profiles, optional Package Manifest defaults and Package-owned Testdata.
- Local CLI, ATT Studio, REST/SSE integration and Server Jobs and Schedules.
- Bounded diagnostics, reports and evidence with secret protection.

## Documentation

- [Documentation map](docs/README.md): start pages for test authors, CLI users, load testers, Studio operators, Server administrators, integrators and contributors.
- [Concepts](docs/concepts/): Package, authoring, execution, configuration and Server lifecycle.
- [Guides](docs/guides/): task-oriented RUN, LOAD and validation procedures.
- [Current CLI Reference](docs/reference/cli.md) and [ATT Remote compatibility guide](docs/remote-client.md).
- [Proposed CLI vNext](docs/interfaces/cli/vnext-proposed.md) is a plan for a later release. The candidate implements only the documented Flow and Native Case subset.
- [Generated Reference Manual](docs/reference.md) and [繁體中文 Reference](docs/reference.zh.md).
- [Server deployment](docs/operations/server-deployment.md), [Studio interfaces](docs/interfaces/studio/), and [Server API v1](docs/interfaces/server-api/).
- [Manual 4.8.0 Template, Excel and Native Case migration guide](docs/guides/migration-4.8.0.md) · [繁體中文](docs/guides/migration-4.8.0.zh.md).
- [Documentation architecture and inventory](docs/system-design/documentation-architecture.md); [history archive](docs/history/README.md).
- [Approved 4.8.0 development and migration plan (not yet released)](docs/system-design/4.8.0-development-plan.md) · [繁體中文](docs/system-design/4.8.0-development-plan.zh.md).

## Build and documentation checks

Use a JDK and Maven to build the project. The source launcher runs prebuilt classes and does not compile code.

~~~sh
mvn clean verify
python3 -B tools/build_reference_manual.py --check
python3 -B tools/verify_documentation.py
./build.sh
~~~

The Server WAR requires Java 17 or later and external Tomcat 10.1+. The Local CLI, Engine, Worker, Remote client and Server API retain the published Java 8 baseline. See the [multi-module build guide](docs/system-design/multi-module-build.md) for maintainer details.
