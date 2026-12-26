#!/bin/sh
set -eu
printf '%s\t%s\n' "$1" "$2" >> "$ATT_CASE_OUTPUT_DIR/migration-effect.txt"
printf 'recorded: %s\t%s\n' "$1" "$2"
