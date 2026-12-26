# ATT v4.8.0-rc.1 quick start

Start at the repository root and set ATT_HOME to the unpacked Local candidate. This offline fixture writes results under its own output directory.

~~~sh
export ATT_PACKAGE_ROOT="$PWD/examples/migrations/v4.8.0/native-package"
cfg="$PWD/examples/migrations/v4.8.0/runtime/config/config.yaml"
"$ATT_HOME/att.sh" validate flow migration.direct.v1 --config "$cfg" --env SIT --format json
"$ATT_HOME/att.sh" run suite testcase/hk/testcase.yaml --case migration.hk.HK01 --config "$cfg" --env SIT --format json
~~~

The first command validates the Flow without executing it. The second runs HK01. Expect PASS and exit 0. Inspect the qualified ID in summary.caseResults. Repeat --case for a batch in source order. Excel supplies static data. Workbook execution, snapshots and Template targets are retired. See [manual migration](guides/migration-4.8.0.md).
