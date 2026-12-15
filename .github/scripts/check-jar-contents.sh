#!/usr/bin/env bash
# Lists the entries of a plugin jar and fails when it bundles a package that must be relocated under
# so/alaz/slate/libs/, left to the server or downloaded by Paper as a runtime library, or holds more than one
# copy of a file that must be unique.
set -euo pipefail

if [ "$#" -ne 1 ]; then
  echo "usage: $0 <jar>" >&2
  exit 2
fi

jar="$1"
if [ ! -f "$jar" ]; then
  echo "::error::$jar does not exist."
  exit 1
fi

# Root paths no entry may start with.
forbidden_prefixes=(
  kotlin/
  kotlinx/
  so/alaz/taffy/
  org/bstats/
  dev/faststats/
  org/slf4j/
  com/zaxxer/
  org/sqlite/
  org/postgresql/
  com/mysql/
  org/mariadb/
  org/jetbrains/exposed/
  so/alaz/slate/libs/exposed/
)

# Entry names that may appear at most once.
unique_entries=(
  META-INF/LICENSE
  META-INF/faststats.properties
)

entries="$(unzip -Z1 "$jar")"
entry_count="$(printf '%s\n' "$entries" | awk 'END { print NR }')"
echo "$jar: $entry_count entries, $(wc -c < "$jar" | tr -d '[:space:]') bytes"

echo "::group::Entries of $jar"
printf '%s\n' "$entries"
echo "::endgroup::"

failed=0

for prefix in "${forbidden_prefixes[@]}"; do
  found="$(printf '%s\n' "$entries" | awk -v prefix="$prefix" 'index($0, prefix) == 1')"
  if [ -n "$found" ]; then
    found_count="$(printf '%s\n' "$found" | awk 'END { print NR }')"
    echo "::error::$jar has entries under $prefix ($found_count)"
    printf '%s\n' "$found" | awk 'NR <= 20 { print "  " $0 }'
    failed=1
  fi
done

for name in "${unique_entries[@]}"; do
  copies="$(printf '%s\n' "$entries" | awk -v name="$name" '$0 == name { n++ } END { print n + 0 }')"
  if [ "$copies" -gt 1 ]; then
    echo "::error::$jar has more than one $name ($copies)"
    failed=1
  fi
done

if [ "$failed" -ne 0 ]; then
  exit 1
fi

echo "$jar holds no forbidden or duplicated entries."
