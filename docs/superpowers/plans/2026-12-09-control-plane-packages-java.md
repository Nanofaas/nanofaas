# Piano di implementazione dei package Java del control plane

> **Per l’esecuzione** — usare `superpowers:subagent-driven-development` o `superpowers:executing-plans` per un incremento alla volta. DeepSeek via Claude Code sullo Spark con `--effort xhigh`, con revisione indipendente e collaudo locale di Codex.

**Obiettivo** — rendere espliciti i confini di input, formato del catalogo e adattatore ScaleCube prima del porting Rust.

**Architettura** — package Java interni ai progetti Gradle attuali, visibilità ristretta e regole di dipendenza mirate. I punti di ingresso e gli owner del runtime restano quelli esistenti.

**Tecnologie** — Java 25, Gradle Wrapper, Spring Boot, Jackson, JUnit 5, ArchUnit e ScaleCube 2.7.12.

**Specifica** — [Confini dei package Java e Rust](../specs/2026-12-09-control-plane-packages-design.md).

## Vincoli e verifiche trasversali

- [ ] Iniziare da `728e5100` o da un fast-forward verificato, in una copia di lavoro distinta dalle modifiche locali. Registrare SHA, JDK e versione Gradle. Confrontare gli SDK con la baseline di esecuzione.
- [ ] Aggiornare GitNexus e fare impact analysis sui simboli Java prima delle modifiche di prodotto, come richiesto da `AGENTS.md`. L’indice o il runner non risultano disponibili nel checkout usato per scrivere il piano. Riportare gli attraversamenti e le incertezze prima di cambiare i sorgenti.
- [ ] Eseguire i comandi dei singoli task prima del refactoring per conoscere gli esiti di partenza. Usare loopback e fixture locali. Tenere separati i fix Java già entrati in `728e5100` e il lavoro della [issue Holt #365](https://github.com/Nanofaas/nanofaas-control-plane-java/issues/365).
- [ ] Codex verifica e registra per ogni incremento file di contratto modificati, punti d’ingresso, stato posseduto, test eseguiti e SHA da consegnare a Rust. Versionare fixture sintetiche o già autorizzate con SHA Java, comando generatore e risultato atteso. Preparare una fixture negativa per ciascuna nuova regola architetturale.

## 1. Package dell’input JSON

**File** — `platform/control-plane/src/main/java/it/unimib/datai/nanofaas/controlplane/{api/RawJsonDeserializer.java,api/IngressInvocationRequest.java,api/InvocationController.java,json/RawJsonReader.java,dispatch/ExternalDispatcher.java}` e `platform/libs/execution-runtime/src/main/java/it/unimib/datai/nanofaas/controlplane/input/RetainedInputEstimator.java`.

- [ ] Eseguire `RawJsonDeserializerTest`, `InvocationQuotaLifecycleIntegrationTest`, `InvocationControllerTest` e `:execution-runtime:test` sul riferimento. Verificare che siano coperti valore grezzo preservato, fallback di copia dei token e parità dei conteggi. Coprire esplicitamente documento vuoto o con coda e limiti esatti di nodi, profondità e larghezza se le prove esistenti non li esercitano già sul confine.
- [ ] Spostare `RawJsonDeserializer` nel package `controlplane.json` accanto a `RawJsonReader`. Mantenere `RawJsonReader.read(byte[])` come entry point per `ExternalDispatcher`. Rendere `slice(JsonParser, byte[])` e `shape(JsonParser, JsonGenerator)` package-private. Rendere accessibili il deserializzatore per `@JsonDeserialize` e la chiave `SOURCE` per `InvocationController`. Aggiornare import, test e riferimenti AOT mantenendo identico il binding. Lasciare `RetainedInputEstimator` e i permessi in `execution-runtime`.
- [ ] Aggiungere a `CoreArchitectureTest` una regola che vieti a `controlplane.json` di dipendere da API, registry o scheduler. La fixture negativa deve dimostrare che un accesso dal parser all’API viene rilevato. Verificare anche la deserializzazione con configurazione AOT quando il tipo annotato cambia package.
- [ ] Eseguire `./gradlew :control-plane:test -PcontrolPlaneModules=all --tests '*RawJsonDeserializerTest' --tests '*InvocationControllerTest' --tests '*InvocationQuotaLifecycleIntegrationTest' --tests '*CoreArchitectureTest'` e `./gradlew :execution-runtime:test --tests '*RetainedInputEstimatorTest' --tests '*RawJsonInputTest'`. Chiudere con un commit dedicato.

## 2. Package del formato catalogo

**File** — `platform/control-plane/src/main/java/it/unimib/datai/nanofaas/controlplane/registry/{FunctionCatalog.java,FunctionCatalogSnapshot.java,FunctionCatalogRuntimeHints.java}`. Creare `registry/catalog/FunctionCatalogCodec.java` e spostare nel package del codec il record dello snapshot e il registrar AOT. Aggiornare `ControlPlaneApplication.java` e `FunctionCatalogRuntimeHintsTest.java` per il nuovo package.

- [ ] Fissare con `FunctionCatalogTest` e `FunctionCatalogMutationContractTest` il formato schema 1, l’ordinamento, il rifiuto di duplicati e schema sconosciuto, e gli errori di pubblicazione. Verificare il ripristino di metadati e configurazione del provider dopo il riavvio.
- [ ] Definire `FunctionCatalogCodec(ObjectMapper, Validator)`, `List<RegisteredFunction> decode(byte[])`, `List<RegisteredFunction> validateAndSort(Collection<RegisteredFunction>)` e `byte[] encodeValidated(List<RegisteredFunction>)`. Il codec possiede schema, ordinamento e validazione. `FunctionCatalog.save` valida prima di creare il temporaneo e serializza la lista validata solo dopo averlo aperto, come oggi. Mantenere nell’owner storage `load()` e `save(Collection<RegisteredFunction>)`, eccezioni diagnostiche con path, permessi, file temporaneo, sync, rename e sync della directory.
- [ ] Registrare il record privato e il suo grafo negli AOT hints. Verificare che nessun tipo di forma su disco passi al coordinatore e che il codec non dipenda da filesystem, componenti Spring o provider. Usare una violazione intenzionale nel test della regola.
- [ ] Eseguire `./gradlew :control-plane:test -PcontrolPlaneModules=all --tests '*FunctionCatalog*Test' --tests '*ManagedDeploymentCoordinatorTest' --tests '*CoreArchitectureTest'`. Congelare fixture valide e invalide per Rust dopo aver verificato anche la precedenza degli errori. Chiudere con un commit dedicato.

## 3. Package dell’adattatore wire P2P

**File** — `platform/modules/p2p-discovery/src/main/java/it/unimib/datai/nanofaas/modules/p2pdiscovery/{PeerCluster.java,PeerClusterCodec.java}` e i test `PeerClusterCodecTest.java` e `PeerClusterTest.java` nello stesso modulo Gradle.

- [ ] Spostare l’implementazione del codec nel package `p2pdiscovery.wire`. Esporre solo `public static MessageCodec create()` da una classe finale `ScaleCubeWireCodec` con costruttore privato. Mantenere un adattatore `PeerClusterCodec` package-private nel package precedente finché lo usano le fixture esistenti. `PeerCluster` mantiene il binding del trasporto e tutta la membership. Il nuovo package può dipendere da Java e ScaleCube, senza dipendenze inverse su stato P2P, offload o API.
- [ ] Verificare con ArchUnit e una fixture negativa che il package wire non raggiunga l’orchestrazione del cluster. Confrontare le fixture wire con le catture del commit Java già fissato nel repository Rust e con il commit Java candidato. Verificare payload applicativo, sync, gossip, metadata, ping e pingAck. Preservare filtro di deserializzazione, limiti di header e collezioni e rifiuto delle classi estranee. Conservare il percorso delle fixture fissate e documentare il comando per il nuovo checkout, inclusi i nuovi file richiesti dal compilatore del probe.
- [ ] Eseguire `./gradlew :control-plane-modules:p2p-discovery:test -PcontrolPlaneModules=all --tests '*PeerClusterCodecTest' --tests '*PeerClusterTest'` e `./gradlew :control-plane:test -PcontrolPlaneModules=all --tests '*ModuleBoundaryArchitectureTest' --tests '*CoreArchitecture*'`. In un’invocazione separata eseguire `./gradlew :control-plane:test -PcontrolPlaneModules=none --tests '*CoreOnlyApiTest' --tests '*CoreArchitecture*'`. Chiudere con un commit dedicato.
- [ ] Consegnare al piano Rust gli SHA per input, catalogo e P2P, le fixture e i risultati delle due revisioni. Segnalare ogni differenza già presente su Java come lavoro distinto, con il caso riprodotto.
