#!/bin/bash
set -euo pipefail
# Host-only check of Join.trimRange (#365). No phone, simulator or media files.
module_root="$(cd "$(dirname "$0")/../.." && pwd)"
output_dir="$(mktemp -d "${TMPDIR:-/tmp}/pulse-trim-range.XXXXXX")"
trap 'rm -rf "$output_dir"' EXIT
sources=()
for source in "$module_root/ios/Merge/"*.swift; do
  [[ "$source" == */MergeJob.swift ]] || sources+=("$source")
done
xcrun swiftc -swift-version 5 -suppress-warnings -parse-as-library \
  "$module_root/tests/trim-range/Types.swift" \
  "$module_root/ios/Probe.swift" "${sources[@]}" \
  "$module_root/tests/trim-range/Main.swift" -o "$output_dir/trim-range"
"$output_dir/trim-range"
