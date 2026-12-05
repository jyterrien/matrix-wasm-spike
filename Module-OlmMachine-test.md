# Module OlmMachine Wasm en Quarkus JVM et natif : résultats du test

Spike Wasm → JVM, palier 2 · 22 novembre 2026

## Synthèse

Le module OlmMachine de 1,2 Mo tient en Quarkus JVM et en natif : les 4 tests passent en JVM, et l'exécutable natif se construit en 2 min 50 s. Mais le natif est **4,6 fois plus lent que la JVM** sur ce benchmark, alors que les deux étaient à égalité avec le module Megolm.

## Les mesures, côte à côte

|  | Megolm (331 Ko), JVM | Megolm, natif | OlmMachine (1,2 Mo), JVM | OlmMachine, natif |
| --- | --- | --- | --- | --- |
| Démarrage rapporté par Quarkus | 0,458 s | 0,013 s | 0,439 s | 0,013 s |
| Instanciation du module | 70 ms | 5 ms | 117 ms | 20 ms |
| RSS après le bench | 198 Mo | 103 Mo | 264 Mo | 111 Mo |
| Opération mesurée | 4,49 ms | 4,63 ms | **9,89 ms** | **45,58 ms** |

Attention : la dernière ligne ne compare pas deux versions de la même opération. Pour Megolm, c'est un aller-retour chiffrer + déchiffrer de 2 Ko. Pour OlmMachine, c'est la création complète d'une machine (génération de clés de compte).

## Ce que cela montre

- **Le natif garde ses avantages de démarrage et de mémoire** : 13 ms et 111 Mo, même avec un module 3,7 fois plus gros. Le coût en mémoire du module est faible (111 Mo contre 103 Mo).
- **L'écart de débit est nouveau.** La création d'une machine coûte environ 10 ms en JVM et environ 46 ms en natif. Hypothèses, non vérifiées : la JVM profite de son compilateur JIT avec profilage, que le natif n'a pas, et ce calcul intensif en arithmétique en profite beaucoup. Cela ne peut pas être affirmé sans mesure.
- **La mesure JVM n'est peut-être pas en régime établi** : 20 tours d'échauffement sont peu pour un JIT, donc le chiffre JVM pourrait encore baisser.
- **Les tests `@QuarkusTest` ne mesurent pas l'AOT.** Le log indique « DEV/TEST mode, interpreter will be used », ce qui explique les 11 s de la classe de test. Seul `measure.sh` (mode prod) utilise le bytecode généré.
- **Aucun avertissement de repli sur l'interpréteur** dans l'extrait de log disponible, ce qui suggère que toutes les fonctions du module ont été compilées en bytecode. Cela ne peut pas être affirmé à 100 % sans le log complet du build.

## À propos de l'erreur au shutdown

L'`IllegalAccessError` de `org.jboss.threads` vient de Java 25 (Quarkus 3.30.6 n'y est pas encore adapté) et n'a pas empêché les tests de passer ni le bench de répondre. Elle n'a rien à voir avec le Wasm. Pour la supprimer, ajouter `--add-opens java.base/java.lang=ALL-UNNAMED` à l'`argLine` de surefire et aux options de la JVM.

## Ce qu'il reste à établir

1. **Le test d'intégration natif.** Les logs montrent `package -Dnative` réussi, mais `OlmResourceIT` n'y apparaît pas. Lancer `./mvnw verify -f quarkus-olm/pom.xml -Dnative`.
2. **La taille de l'exécutable**, et la ligne `runner.jar` de la section « Top 10 origins of code area » du log de build (elle était de 2,31 Mo avec 331 Ko de Wasm). C'est elle qui dit ce que coûte ce module en natif.
3. **Un bench en régime établi** : `curl "localhost:8080/olm/bench?n=200&warmup=100"` sur le jar JVM puis sur l'exécutable natif.

## Ce que cela implique pour la décision

La création de machine se fait une fois par processus, donc 46 ms en natif ne gêne pas. Ce qui compte, ce sont les opérations répétées : établir des sessions Olm vers chaque appareil et partager les clés de salon, qui sont des opérations de courbes elliptiques. Il n'est pas encore établi qu'elles subiront le même écart.

Un bench représentatif du palier 2 est donc plus utile que de peaufiner celui-ci : ajouter au wrapper la création d'une session Olm entre deux machines et le chiffrement/déchiffrement d'un message, puis les mesurer en JVM et en natif. Pour avoir le facteur réel de surcoût, il manque aussi une mesure de référence côté FFI : chronométrer 50 créations d'`OlmMachine` dans le binding, avec la réserve que son store est en SQLite sur disque, donc ce n'est pas le même travail.

Ces opérations, puis le chantier du store persistant, sont les prochaines étapes pour départager JVM et natif.
