#!/usr/bin/env bash
# Mesure démarrage, mémoire et débit : jar JVM puis exécutable natif (ceux qui existent).
# Lancer après : mvn package   (JVM)    puis    mvn package -Dnative   (natif)
set -uo pipefail
cd "$(dirname "$0")"

run() {   # $1 = libellé ; le reste = commande
  local label=$1; shift
  local log; log=$(mktemp)
  local start; start=$(date +%s%N)
  "$@" >"$log" 2>&1 &
  local pid=$!
  for _ in $(seq 1 300); do curl -sf localhost:8080/olm/info >/dev/null && break; sleep 0.1; done
  local up=$(( ($(date +%s%N) - start) / 1000000 ))
  echo "== $label"
  echo "   premier /ping OK après ${up} ms (mesure externe)"
  grep -m1 -i "started in" "$log" | sed 's/^/   /' || true
  echo -n "   info  : "; curl -s localhost:8080/olm/info; echo
  echo -n "   bench : "; curl -s "localhost:8080/olm/bench?n=50&warmup=20"; echo
  echo -n "   conv  : "; curl -s "localhost:8080/olm/conversations?n=50&messages=10&warmup=20"; echo
  echo -n "   fanout: "; curl -s "localhost:8080/olm/fanout?devices=50&runs=30&warmup=10"; echo
  echo "   RSS   : $(ps -o rss= -p "$pid" | awk '{printf "%.0f Mo", $1/1024}')"
  kill "$pid" 2>/dev/null; wait "$pid" 2>/dev/null
  grep -i -m5 "warn.*\(interpret\|too big\|too large\)" "$log" | sed 's/^/   LOG   : /' || true
}

[ -f target/quarkus-app/quarkus-run.jar ] && run "JVM (bytecode généré au build)" java -jar target/quarkus-app/quarkus-run.jar
runner=$(ls target/*-runner 2>/dev/null | head -1 || true)
[ -n "${runner}" ] && run "Natif" "./${runner}"
exit 0
