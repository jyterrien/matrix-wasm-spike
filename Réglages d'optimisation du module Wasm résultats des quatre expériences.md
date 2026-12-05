# Réglages d'optimisation du module Wasm : résultats des quatre expériences

Spike Wasm → JVM, palier 2 · 28 novembre 2026

## Synthèse

Les quatre réglages se construisent en natif et passent les tests. L'explication des classes périmées est donc confirmée : le seul changement entre l'échec et le succès est le `clean` ajouté au script. Surtout, `opt-level=3` accélère le natif d'environ 28 %.

## Résultats

| Réglage | `.wasm` | Exécutable natif | Création de machine | Conversation | Partage de clé (50 appareils) | RSS natif |
| --- | --- | --- | --- | --- | --- | --- |
| `s` sans `wasm-opt` | 1 289 925 | 76,3 Mo | 48,8 ms | 71,8 ms | 403,9 ms | 71 Mo |
| `s` + `-Oz` | 1 045 561 (−19 %) | 72,7 Mo (−4,7 %) | 46,0 ms | 67,2 ms | 386,0 ms | 68 Mo |
| `3` sans `wasm-opt` | 1 543 013 (+20 %) | 75,8 Mo (−0,8 %) | 39,9 ms | 51,4 ms | 286,8 ms | 109 Mo |
| `3` + `-O3` | 1 358 914 (+5 %) | 74,1 Mo (−2,9 %) | **34,6 ms** | **45,0 ms** | 284,4 ms | 113 Mo |

Pour la JVM, aucun réglage ne change rien de façon visible : le partage de clé reste entre 101 et 120 ms, la création de machine entre 13,5 et 14,6 ms, ce qui est dans le bruit habituel (jusqu'à 35 % d'une exécution à l'autre).

## Ce qu'on en tire

- **`opt-level=3` est le levier qui compte pour le natif.** Les deux réglages en `3` donnent des résultats très proches : environ −29 % sur le partage de clé (404 → 285 ms), −28 % à −37 % sur la conversation, −18 % à −29 % sur la création de machine. C'est cohérent d'un réglage à l'autre et supérieur au bruit du natif (environ ±10 %), donc il est jugé réel.
- **Hypothèse d'explication, non vérifiée :** la JVM recompile le bytecode à chaud et rattrape une bonne partie de la qualité de l'optimisation, alors que le natif ne compile qu'une fois, à partir de ce qu'on lui donne.
- **`wasm-opt` sert surtout à réduire la taille.** `-Oz` retire 19 % du module et 3,6 Mo de l'exécutable sans effet mesurable sur la vitesse (−4 % à −6 %, sous le bruit). `-O3` après `opt-level=3` retire 12 % du module, 1,7 Mo, et améliore un peu la création de machine et la conversation (−12 %), pas le partage de clé.
- **Le prix de `opt-level=3`** : un module 20 % plus gros et environ 40 Mo de mémoire en plus en natif (109 à 113 Mo contre 68 à 71 Mo). La cause de cette hausse de mémoire n'est pas expliquée.

## Où ça nous mène

Avec `opt-level=3`, le natif est à environ 2,5× la JVM sur le partage de clé (285 ms contre 108 à 116 ms), contre 4× avant. En pratique, 1 s de partage de clé correspond à environ 175 appareils en natif contre environ 460 en JVM. L'écart se réduit, mais n'est pas supprimé : le choix natif ou JVM reste lié à la taille des salons visés.

## Recommandation

- Passer `wasm.opt.level` à `3` pour le build natif, avec `wasm.opt.flags=none` (pas de dépendance à binaryen).
- N'ajouter `-O3` que si la taille de l'image importe : le gain de vitesse est faible.
- Chaque réglage n'a été mesuré qu'une fois. Pour confirmer le gain, il faudrait au moins deux ou trois exécutions de `s none` et `3 none`.

## Deux points à vérifier

- **Le message `using interpreted mode for WASM function index: 181`**, vu avec `3_O3`, apparaît-il aussi pour `3 none` ? Si oui, une fonction trop grosse reste interprétée. Les benchs ne semblent pas en souffrir, mais on ne sait pas si elle est sur un chemin chaud. Pour la repérer, mettre `quarkus.chicory.modules.olm.compiler.interpreter-fallback=fail` : le build échouera en nommant la fonction.
- **L'état actuel de l'arbre de travail** : le dernier réglage lancé (`3 -O3`) est resté installé. Pour revenir au défaut, utiliser la commande indiquée à la fin du script `experiment.sh`, ou le garder si `3` est retenu.

## Suite proposée

Fixer `opt-level=3` par défaut dans le pom, et mettre à jour la feuille de calcul et le Claude Doc précédent avec ces nouveaux chiffres.
