#!/bin/sh
set -eu
if [ -f "$ATT_CASE_OUTPUT_DIR/migration-effect.txt" ]; then
  rm "$ATT_CASE_OUTPUT_DIR/migration-effect.txt"
  printf 'removed: true\n'
else
  printf 'removed: false\n'
fi
