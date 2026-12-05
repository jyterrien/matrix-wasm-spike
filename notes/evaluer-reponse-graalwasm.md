# À évaluer : réponse « GraalWasm en natif / Chicory AOT » (autre discussion)

Statut : en attente. Texte conservé tel quel ci-dessous, suivi d'une grille de vérification.

## Texte de la réponse

````markdown
Oui, c'est possible, mais il y a deux pièges, et il existe une alternative à envisager.
GraalWasm en natif
GraalWasm est un langage Truffle. Il fonctionne dans un native image, et Chicory n'a alors pas besoin d'être là : le module wasm est exécuté par l'interpréteur Truffle, puis compilé à chaud par le compilateur Graal embarqué dans l'image.
Piège 1 : Mandrel ne convient probablement pas. Mandrel est une distribution allégée de `native-image` pour Quarkus, sans support des langages Truffle ni de la compilation à l'exécution. Il faut un GraalVM complet (Oracle GraalVM ou GraalVM CE), par exemple via `quarkus.native.builder-image` avec une image GraalVM. Vérifie la compatibilité avec ta version de Quarkus.
Piège 2 : l'API est différente. Chicory et GraalWasm n'ont pas la même API, donc il faut une abstraction.

```xml
<dependency>
  <groupId>org.graalvm.polyglot</groupId>
  <artifactId>polyglot</artifactId>
  <version>${graalvm.version}</version>
</dependency>
<dependency>
  <groupId>org.graalvm.polyglot</groupId>
  <artifactId>wasm</artifactId>
  <version>${graalvm.version}</version>
  <type>pom</type>
</dependency>

```


```java
try (Context ctx = Context.newBuilder("wasm").build()) {
    Source src = Source.newBuilder("wasm", ByteSequence.create(wasmBytes), "lib").build();
    ctx.eval(src);
    Value fn = ctx.getBindings("wasm").getMember("main").getMember("ma_fonction");
    int r = fn.execute(1, 2).asInt();
}

```

Retirer Chicory du build natif
Mets les deux implémentations derrière une interface (`WasmEngine`) et choisis au build :

* avec `@IfBuildProfile("native")` / `@UnlessBuildProfile("native")` sur les beans producteurs, ou `@IfBuildProperty` ;
* ou avec un profil Maven qui échange la dépendance Chicory contre GraalWasm pour le build natif.

Le code Chicory inatteignable est de toute façon éliminé par native-image, mais autant ne pas le garder.
Alternative : rester sur Chicory avec son compilateur AOT
Si Chicory est lent en natif, c'est probablement parce que son compilateur runtime génère du bytecode à la volée, ce qui est impossible dans un native image. Il retombe alors sur l'interpréteur, très lent. Chicory propose un compilateur à la build (plugin Maven `chicory-compiler-maven-plugin`) qui traduit le wasm en classes Java pendant la compilation. native-image les compile ensuite en code machine, sans rien de dynamique. Ça évite de changer d'API et de runtime GraalVM, et c'est souvent la solution la plus simple pour Quarkus/Mandrel. Vérifie la doc Chicory pour la syntaxe de ta version.
Choix

* Chicory AOT : changement minimal, Mandrel conservé, bonnes perfs en natif. À essayer en premier.
* GraalWasm : pertinent si tu es prêt à passer sur GraalVM complet et à maintenir une abstraction. Le démarrage est un peu plus lourd, et les perfs dépendent de la compilation Truffle.

Si tu me dis quelle version de Quarkus/Chicory tu utilises et ce que « moins efficace » recouvre (temps d'exécution, démarrage, taille), je peux t'orienter plus précisément.
````

## Ce que nos mesures éclairent déjà (à confirmer lors de l'évaluation)

- **« Chicory AOT à la build » est déjà ce que fait `quarkus-chicory` 0.0.1** dans ce spike : le log du natif indique
  « PROD/NATIVE mode enabled + static Wasm payload, build-time compiler will be used », et les classes générées apparaissent au build
  (`OlmModuleMachine*`). L'alternative « à essayer en premier » est donc déjà essayée.
- **Le diagnostic « Chicory lent en natif parce que le compilateur runtime retombe sur l'interpréteur »** décrit un vrai mode
  (dev/test : « DEV/TEST mode, interpreter will be used »), mais ce n'est pas ce qui se passe ici en prod/natif.
- **Débit natif mesuré** avec Chicory AOT + Mandrel 23.1 (JDK 21) : Megolm 2 Ko ≈ 4,6 ms par aller-retour (comme la JVM) ;
  création d'`OlmMachine` ≈ 45 ms en natif contre ≈ 10 ms en JVM ; partage de clé vers 50 appareils ≈ 376 à 416 ms en natif contre ≈ 92 à 103 ms en JVM
  (écart de 2 à 4× côté natif). C'est ce chiffre qu'une alternative GraalWasm devrait battre pour être intéressante.

## Points à vérifier dans la réponse

- [ ] Mandrel ne supporte pas les langages Truffle : exact pour la version utilisée ? Quelle image de build GraalVM pour Quarkus 3.30.x ? (`quarkus.native.builder-image`)
- [ ] Coordonnées Maven et version de `org.graalvm.polyglot:polyglot` / `wasm` ; compatibilité avec le JDK de build.
- [ ] L'exemple de code : la source est nommée `"lib"` mais l'accès se fait par `getMember("main")`. Cohérent ? (à vérifier dans la doc GraalWasm)
- [ ] WASI : comment brancher `wasi_snapshot_preview1` dans GraalWasm (option de contexte) pour un module Rust `wasm32-wasip1` ? Notre module en a besoin (`random_get`, `clock_time_get`, …).
- [x] Nom du plugin Maven du compilateur Chicory : `com.dylibso.chicory:chicory-compiler-maven-plugin` (goal `compile`) : confirmé dans le dépôt Chicory 1.7.5 et sa documentation.
- [ ] Gain réel attendu de GraalWasm sur le calcul cryptographique (écart de 3 à 4× vu en natif) par rapport au coût : GraalVM complet, taille et temps de build de l'image, abstraction `WasmEngine` à maintenir.
- [ ] Mesure : même banc (`/olm/fanout`, `/olm/conversations`) derrière une interface `WasmEngine`, implémentation GraalWasm comparée à Chicory AOT.
