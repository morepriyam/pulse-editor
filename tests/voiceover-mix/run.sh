#!/bin/bash
set -euo pipefail
# Host-only AVFoundation regression. No phone, microphone, signing or simulator lease.
module_root="$(cd "$(dirname "$0")/../.." && pwd)"
output_dir="${1:-$(mktemp -d /tmp/pulse-voiceover-mix.XXXXXX)}"
mkdir -p "$output_dir"
ffmpeg -hide_banner -loglevel error -y -f lavfi -i color=c=blue:s=160x96:r=30:d=20 \
  -f lavfi -i sine=frequency=220:sample_rate=48000:duration=20 -c:v libx264 -pix_fmt yuv420p -bf 0 \
  -c:a aac -ac 1 -movflags +faststart -shortest "$output_dir/source.mp4"
ffmpeg -hide_banner -loglevel error -y -f lavfi -i sine=frequency=880:sample_rate=48000:duration=60 \
  -c:a pcm_s16le -ac 1 "$output_dir/narration.caf"
# Distinct notes across one recording expose missing words, wrong speeds and pitch shifts.
ffmpeg -hide_banner -loglevel error -y -f lavfi \
  -i "aevalsrc='0.2*sin(2*PI*t*if(lt(t,8),440+110*floor(t),if(lt(t,20),1430,if(lt(t,24),1870,2090))))':s=48000:d=24.25" \
  -c:a pcm_s16le "$output_dir/markers.caf"
# Two seconds at a second frequency reveal whether the final syllables were preserved
# when fitting a take that originally ended past the last frame.
ffmpeg -hide_banner -loglevel error -y -f lavfi -i sine=frequency=880:sample_rate=48000:duration=12 \
  -f lavfi -i sine=frequency=1320:sample_rate=48000:duration=2 \
  -filter_complex '[0:a][1:a]concat=n=2:v=0:a=1' -c:a pcm_s16le "$output_dir/fitted.caf"
ffmpeg -hide_banner -loglevel error -y -f lavfi -i testsrc2=s=160x96:r=30:d=3 \
  -f lavfi -i sine=frequency=440:sample_rate=48000:duration=3 -c:v libx264 -pix_fmt yuv420p \
  -x264-params 'b-adapt=0:bframes=3:b-pyramid=normal:keyint=120:scenecut=0' \
  -c:a aac -ac 1 -movflags +faststart -shortest "$output_dir/moving.mp4"
sources=()
for source in "$module_root/ios/Merge/"*.swift; do
  [[ "$source" == */MergeJob.swift ]] || sources+=("$source")
done
swiftc -swift-version 5 -suppress-warnings -parse-as-library \
  "$module_root/tests/voiceover-mix/Types.swift" \
  "$module_root/ios/Probe.swift" "${sources[@]}" \
  "$module_root/tests/voiceover-mix/Main.swift" -o "$output_dir/mix-regression"
"$output_dir/mix-regression" "$output_dir"
python3 "$module_root/tests/voiceover-mix/verify.py" "$output_dir"
printf 'Native audio evidence: %s\n' "$output_dir"
