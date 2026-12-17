# Synthetic 4.6.2-shaped Package migration input

This is a Package-only migration fixture with one Legacy Excel Case and one
Legacy Template. Its workbook row contains only `SYN-001`, `smoke`,
`ISSUE512_SYNTHETIC`, and `SYNTHETIC ONLY`. It has no credentials, external
endpoints, deployment state, or real test data.

The input is intended to be copied under `target/` before running the offline
migrator. First capture the dry-run JSON, then migrate to a new sibling output
directory and validate the resulting Flow and Native Definition. Keep the
original fixture unchanged and verify the workbook bytes at
`testdata/issue512_synthetic.xlsx` are identical to the source workbook. The
fixture does not prove populated Server database migration or rollback/restart
behavior.
