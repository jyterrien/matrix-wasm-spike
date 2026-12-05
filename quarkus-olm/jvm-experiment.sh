#!/usr/bin/env bash
# Comparaison JVM seule : réglages du module Wasm x drapeau -XX:-DontCompileHugeMethods, REPS mesures chacun (3 par défaut).
# Pas de build natif : rapide (quelques minutes en tout).
#
# Usage : ./jvm-experiment.sh                       # "s -Oz", "s none", "3 none"
#         REPS=5 ./jvm-experiment.sh "s -Oz"
# Réglages : "<opt-level rustc> <options wasm-opt | none>" (wasm-opt requis sauf "none").
set -uo pipefail
cd "$(dirname "$0")"
MVNW=../mvnw
OUT=experiments-results
REPS=${REPS:-3}
mkdir -p "$OUT"

configs=("$@")
[ ${#configs[@]} -eq 0 ] && configs=("s -Oz" "s none" "3 none")

for cfg in "${configs[@]}"; do
  level=${cfg%% *}
  flags=${cfg#* }
  name="${level}_${flags//-/}"
  echo "=== $name : opt-level=$level, wasm-opt=$flags"

  $MVNW -q -f ../matrix-crypto-wasm/pom.xml package -DskipTests \
      -Dwasm.opt.level="$level" -Dwasm.opt.flags="$flags" || { echo "ECHEC build wasm ($name)"; continue; }
  ./copy-wasm.sh > /dev/null
  $MVNW -q clean package -DskipTests || { echo "ECHEC build Quarkus ($name)"; continue; }

  for tag in default hugeOK; do
    opts=""
    [ "$tag" = hugeOK ] && opts="-XX:-DontCompileHugeMethods"
    for i in $(seq 1 "$REPS"); do
      f="$OUT/jvm_${name}_${tag}_${i}.txt"
      JAVA_TOOL_OPTIONS="$opts" ./measure.sh > "$f" 2>&1
      printf '%s %-8s #%s : ' "$name" "$tag" "$i"
      grep -E "conv|fanout" "$f" | head -2 | tr -s ' ' | tr '\n' ' '
      echo
    done
  done
done

echo
echo "=== Médianes (ms) par réglage et drapeau"
python3 - "$OUT" <<'PY'
import glob, re, statistics, sys, collections
data = collections.defaultdict(lambda: collections.defaultdict(list))
for f in sorted(glob.glob(sys.argv[1] + "/jvm_*.txt")):
    m = re.match(r".*/jvm_(.+)_(default|hugeOK)_\d+\.txt$", f)
    if not m:
        continue
    key = (m.group(1), m.group(2))
    txt = open(f, encoding="utf-8", errors="ignore").read()
    for field in ("ms_per_machine", "ms_per_conversation", "ms_per_share"):
        v = re.search(r'"%s":([0-9.]+)' % field, txt)
        if v:
            data[key][field].append(float(v.group(1)))
print("%-10s %-8s %4s %10s %14s %12s" % ("réglage", "drapeau", "n", "machine", "conversation", "partage"))
for (name, tag), fields in sorted(data.items()):
    n = len(fields["ms_per_share"])
    med = lambda k: statistics.median(fields[k]) if fields[k] else float("nan")
    print("%-10s %-8s %4d %10.2f %14.2f %12.2f" % (name, tag, n, med("ms_per_machine"), med("ms_per_conversation"), med("ms_per_share")))
PY
