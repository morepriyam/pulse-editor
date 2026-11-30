#!/bin/bash
set -euo pipefail
# Host-only check of MergePlan's clip window (#365). No phone, emulator or media files.
# Uses the Kotlin compiler Gradle already downloaded for an Android build (no kotlinc needed).
module_root="$(cd "$(dirname "$0")/../.." && pwd)"
here="$module_root/tests/merge-window"
cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
jar() { # group artifact [version]: the newest cached jar (no -sources)
  find "$cache/$1/$2/${3:-}" -name "$2-${3:-*}.jar" ! -name '*-sources.jar' 2>/dev/null | sort -V | tail -1
}
version="$(basename "$(dirname "$(dirname "$(jar org.jetbrains.kotlin kotlin-compiler-embeddable)")")")"
[[ -n "$version" ]] || { echo "No kotlin-compiler-embeddable in $cache: run an Android build first." >&2; exit 1; }
stdlib="$(jar org.jetbrains.kotlin kotlin-stdlib "$version")"
compiler_cp="$(jar org.jetbrains.kotlin kotlin-compiler-embeddable "$version"):$stdlib"
compiler_cp+=":$(jar org.jetbrains.kotlin kotlin-script-runtime "$version"):$(jar org.jetbrains.kotlin kotlin-reflect)"
compiler_cp+=":$(jar org.jetbrains.kotlin kotlin-daemon-embeddable "$version"):$(jar org.jetbrains.intellij.deps trove4j)"
compiler_cp+=":$(jar org.jetbrains.kotlinx kotlinx-coroutines-core-jvm):$(jar org.jetbrains annotations)"
output_dir="$(mktemp -d "${TMPDIR:-/tmp}/pulse-merge-window.XXXXXX")"
trap 'rm -rf "$output_dir"' EXIT
java -cp "$compiler_cp" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -nowarn -no-stdlib -no-reflect \
  -cp "$stdlib" -d "$output_dir" \
  "$here/stubs/"*.kt \
  "$module_root/android/src/main/java/com/margelo/nitro/pulseeditor/merge/MergePlan.kt" \
  "$here/Main.kt"
java -cp "$output_dir:$stdlib" MainKt
