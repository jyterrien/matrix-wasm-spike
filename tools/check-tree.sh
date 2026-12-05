#!/usr/bin/env bash
# Compare le répertoire courant au MANIFEST.txt livré avec le zip (somme SHA-256 de chaque fichier) :
#   MODIFIÉ   : fichier du zip dont le contenu diffère de celui du zip (vos modifications locales, ou un ancien contenu)
#   MANQUANT  : fichier du zip absent ici
#   EN PLUS   : fichier absent du zip : un reliquat à supprimer, ou l'un de vos propres fichiers
# Ignorés : sorties de build (target/), outils (.git, .mvn, mvnw*), modules .wasm générés, résultats d'expériences, fichiers d'éditeur.
# Usage : tools/check-tree.sh
set -uo pipefail
cd "$(dirname "$0")/.."
[ -f MANIFEST.txt ] || { echo "MANIFEST.txt introuvable (il est livré à la racine du zip)"; exit 2; }

tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
awk '{print $2}' MANIFEST.txt | sort > "$tmp/zip.lst"
find . -type f \
  ! -path './.git/*' ! -path './.mvn/*' ! -path '*/target/*' ! -path './quarkus-olm/experiments-results/*' \
  ! -path './.idea/*' ! -path './.vscode/*' ! -name '*.wasm' ! -name 'mvnw' ! -name 'mvnw.cmd' \
  ! -name '.DS_Store' ! -name '*.iml' ! -name 'MANIFEST.txt' \
  | sed 's|^\./||' | sort > "$tmp/local.lst"

sha256sum -c MANIFEST.txt 2>/dev/null | grep -v ': OK$' > "$tmp/bad.txt" || true
modified=$(grep ': FAILED$' "$tmp/bad.txt" | sed 's/: FAILED$//')
missing=$(comm -23 "$tmp/zip.lst" "$tmp/local.lst")
extra=$(comm -13 "$tmp/zip.lst" "$tmp/local.lst")

show() { [ -n "$2" ] && { echo "== $1"; echo "$2" | sed 's/^/   /'; }; }
show "MODIFIÉ (contenu différent du zip)" "$modified"
show "MANQUANT (dans le zip, absent ici)" "$missing"
show "EN PLUS (absent du zip : reliquat ou fichier à vous)" "$extra"
if [ -z "$modified$missing$extra" ]; then echo "OK : l'arborescence correspond exactement au zip."; exit 0; fi
exit 1
