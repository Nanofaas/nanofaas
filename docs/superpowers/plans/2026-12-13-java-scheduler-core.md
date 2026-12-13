# Estrazione dello scheduler nel core di NanoFaaS Java Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Rendere lo scheduler una libreria Java verificabile separatamente, spostare il runtime obbligatorio nel core e preservare i contratti delle ricette esistenti.

**Architecture:** Il control plane compone `:scheduler` e `:execution-runtime`, che usano `:execution-runtime-api` senza dipendere l'uno dall'altro in produzione. Il motore conserva lo stato delle code, il runtime gestisce tentativi e capacità e le strategie restano in `async-queue` e `sync-queue`. Le nove classi del motore e i relativi test passano da `it.unimib.datai.nanofaas.execution` a `it.unimib.datai.nanofaas.scheduler`. I test di architettura verificano sia il package sia l’artefatto.

**Tech Stack:** Java 25, Gradle Wrapper, plugin NanoFaaS 0.1.7, JUnit Jupiter, AssertJ, ArchUnit, Python 3.12.

**Spec:** [ADR 238](../../architecture/adr-238-engine-boundaries.md), [cambio manuale](../../architecture/0002-manual-scheduler-switching.md), [struttura](../../architecture/module-boundaries-and-layout.md). Base esaminata `b8bfc505f1a41b9c3e209b5c0990d6bf3a836c4c`. Piano complementare in `nanofaas-rust/docs/superpowers/plans/2026-12-13-rust-scheduler-parity.md`.

## Global Constraints

- Usare un worktree pulito da `origin/main`, branch `refactor/java-scheduler-core`. Copiare questo piano se è ancora locale. Registrare lo SHA reale e riconciliare le differenze dalla base prima di intervenire.
- Prima di ogni modifica eseguire GitNexus `impact` upstream sui simboli coinvolti e riportare chiamanti, flussi e rischio. Avvisare prima di HIGH/CRITICAL, approfondire UNKNOWN con riscontri nel sorgente. Per le rinomine usare GitNexus `rename` con anteprima e verifica dei percorsi nel worktree corretto. Per il cambio di package usare lo spostamento delle sole classi elencate in J2 e aggiornare i riferimenti per simbolo. Evitare sostituzioni globali di `execution`.
- L'indice esaminato segnala CRITICAL per `SchedulerEngine` (43 chiamanti diretti, 6 processi), `PendingWorkStore` (66, 5), `StrategyRegistry` (36, 5) e `SchedulingStrategy` (29, 5), inclusi test. `SchedulerSwitchException` è HIGH (1, 3). Per i record `EngineQueueSnapshot` e `PendingEntry` il grafo non risolve il simbolo. Integrare l’analisi con i riferimenti letterali e la compilazione. Riesaminare accodamento, acquisizione, switch e completamento.
- Prima di ogni commit eseguire `git diff --check`, `git diff --cached --check` e `node .gitnexus/run.cjs detect-changes --scope all --repo .` oppure MCP equivalente. Risolvere risultati parziali, troncati o incoerenti. Nei blocchi di commit eseguire questi controlli fra `git add` e `git commit`. Revisionare il diff in staging.
- Conservare lock, clock monotono, worker unico, ordine di rilascio, wire format, metriche, default, CLI e versioni. Il cambio di package interrompe la compatibilità binaria per chi usa direttamente le classi trasferite. Aggiornare import e ricompilare i consumatori. Mantenere invariati `executionruntimeapi`, `execution.admission` e `controlplane.execution`.
- La categoria SLF4J segue la nuova classe `it.unimib.datai.nanofaas.scheduler.QueueObservation`. Nessun alias, classe ponte o doppia emissione. L’adeguamento di NanoLab avverrà separatamente e non blocca l’estrazione Java.
- Nessun nuovo modulo selezionabile, descrittore o versione del plugin.
- Usare solo i moduli della ricetta in verifica. Il censimento dei 13 moduli ufficiali appartiene al controllo del checkout completo. Gli esterni conservano origine, revisione, versione e vincoli.
- Delegare a basso costo solo attività circoscritte come percorsi e fixture. Il responsabile integra, controlla il grafo e riesegue le prove. Un solo push e una PR alla fine, senza merge o pubblicazione impliciti.

## Review Focus

1. [J1](#j1) — Una ricetta core senza sorgenti opzionali trova runtime e API. Il report contiene zero moduli.
2. [J2](#j2) — Una dipendenza vietata verso `scheduler` fallisce anche dopo la migrazione. Il nuovo logger è spento di default ed emette un solo evento per transizione quando abilitato.
3. [J2](#j2) — Switch con acquisizione in corso, retry o scadenza conserva ogni ticket una volta sola. Un rifiuto lascia attivo l'indice precedente.
4. [J3](#j3) — Test dello scheduler esclusi, vuoti o tutti ignorati bloccano la ricetta server anche dopo una build riuscita. La sola CLI rimane indipendente.
5. [J4](#j4) — Core, code singole, entrambe ed esterni mantengono capacità HTTP, strategie, versioni e test locali attesi.

---

## Mappa dei file e responsabilità

| Percorso | Intervento |
| --- | --- |
| `platform/modules/execution-runtime/` → `platform/core/execution-runtime/` (R) | Spostare l'intero progetto, inclusi `api/`, test e fixture. Conservare `:execution-runtime` e `:execution-runtime-api`. |
| `platform/core/scheduler/` (S) | Creare `build.gradle` e trasferire motore, registro, pending store, test e supporto benchmark. |
| `settings.gradle`, `gradle/module-contracts.gradle`, `build.gradle` | Registrare progetti, imporre vincoli e collegare le verifiche server. |
| `platform/control-plane/build.gradle` e `platform/modules/{async-queue,sync-queue,offload}/build.gradle` | Dipendenza esplicita dell'host e dipendenze di solo test dei moduli. |
| `tools/build-tests/build.gradle` e `tools/build-tests/src/test/java/it/unimib/datai/nanofaas/gradle/RepositoryModuleDescriptorsTest.java` (D) | Dichiarare input e verificare la collocazione. |
| `scripts/verify-java-selection.py` e `.github/workflows/selected-java-modules.yml` | Verificare selezioni con soli sorgenti richiesti. |
| `platform/control-plane/src/main/resources/application.yml`, `docs/testing/one-shot-roulette.md`, `platform/modules/offload/src/test/java/it/unimib/datai/nanofaas/modules/offload/oneshot/routing/RouletteQueueE2eTest.java` | Aggiornare categoria di logging, osservazione degli eventi e istruzioni operative. |
| `config/proguard/reviewed-usage.pro`, `config/spotbugs/baseline.xml`, `docs/experiments/scheduler-switching-2026-09/SchedulerSwitchBenchmark.java` | Riallineare riferimenti e descrittori alle classi trasferite, mantenendo mirate le eccezioni esistenti. |
| `docs/architecture/module-boundaries-and-layout.md` e `docs/experiments/scheduler-switching-2026-09/run.sh` | Aggiornare mappa e riproducibilità del banco di misura. |

In R, `M` e `T` indicano rispettivamente `src/main/java/it/unimib/datai/nanofaas/execution` e `src/test/java/it/unimib/datai/nanofaas/execution`. In S indicano `src/main/java/it/unimib/datai/nanofaas/scheduler` e `src/test/java/it/unimib/datai/nanofaas/scheduler`. `H` indica `platform/control-plane/src/test/java/it/unimib/datai/nanofaas/controlplane`. Procedere in ordine J1 → J2 → J3 → J4. Rust può procedere in parallelo.

<a id="j1"></a>
### Task 1: Trasferire runtime e API nel core

**Files:** D, `tools/build-tests/build.gradle`, `settings.gradle`, R, `docs/architecture/module-boundaries-and-layout.md`.

**Interfaces:** `:execution-runtime-api` espone `SchedulingStrategy`, `SchedulingIndex`, `SchedulingTicket` e `SchedulerControl`. `:execution-runtime` mantiene le fixture e `verifyNoForbiddenDependencies`.

- [ ] **Step 1: Registrare una baseline ripetibile.** Da checkout completo eseguire i comandi seguenti. Salvare fuori dal repository i nomi delle classi e dei casi JUnit, inclusi esclusi e falliti, per confrontarli dopo J2. Diagnosticare ogni errore prima di procedere.

```sh
git rev-parse HEAD
./gradlew :execution-runtime:test :execution-runtime:verifyNoForbiddenDependencies :verifyModuleContracts --rerun-tasks
python3 scripts/verify-java-selection.py core --max-workers=3 --console=plain
```

- [ ] **Step 2: Scrivere il test di layout.** In D aggiornare le due voci di `PLATFORM_PROJECTS` ai percorsi di R e R/api. In `structuralProjectsAreRegisteredBySettingsAndCarryNoDescriptor` aggiungere le asserzioni e dichiarare come input Gradle i build file di `platform/core/**` escluso `**/build/**`.

```java
assertThat(root.resolve("platform/modules/execution-runtime/build.gradle")).doesNotExist();
assertThat(root.resolve("platform/core/execution-runtime/build.gradle")).isRegularFile();
assertThat(root.resolve("platform/core/execution-runtime/api/build.gradle")).isRegularFile();
```

- [ ] **Step 3: Verificare il rosso.** `./gradlew -p tools/build-tests test --tests '*RepositoryModuleDescriptorsTest'` deve fallire sui due percorsi ancora registrati in `settings.gradle`.
- [ ] **Step 4: Spostare e aggiornare.** Eseguire `git mv platform/modules/execution-runtime platform/core/execution-runtime`, modificare soltanto i due `projectDir` e la mappa architetturale corrente. Controllare i riferimenti letterali con `git grep -n 'platform/modules/execution-runtime'` distinguendo l'asserzione negativa e i documenti storici. Conservare l'API accanto al runtime, fuori da `src`.
- [ ] **Step 5: Verificare il verde.** Ripetere i comandi dei passi 1 e 3. Attesi test invariati, stessa identità Gradle, nessun descrittore sotto R, ricetta core valida anche senza le code.
- [ ] **Step 6: Commit dopo i controlli globali.**

```sh
git add settings.gradle tools/build-tests platform/core/execution-runtime docs/architecture/module-boundaries-and-layout.md docs/superpowers/plans/2026-12-13-java-scheduler-core.md
git commit -m "Move execution runtime and its API into platform core"
```

<a id="j2"></a>
### Task 2: Isolare motore e suite dello scheduler

**Files:** D, `settings.gradle`, `gradle/module-contracts.gradle`, `R/build.gradle`, `S/build.gradle`, `R/T/RuntimeArchitectureTest.java`, nuovo `S/T/SchedulerArchitectureTest.java`, i quattro build file di host e moduli nella mappa, `docs/experiments/scheduler-switching-2026-09/run.sh`. Trasferire i seguenti file da `execution` a `scheduler`. Aggiornare anche i consumatori, i test di architettura e le configurazioni elencati sotto.

| Da R a S | File |
| --- | --- |
| M | `SchedulerEngine.java`, `PendingEntry.java`, `PendingWorkStore.java`, `EngineDispatch.java`, `EngineReadiness.java`, `EngineQueueSnapshot.java`, `StrategyRegistry.java`, `SchedulerSwitchException.java`, `QueueObservation.java` |
| T, sempre | `PendingWorkStoreTest.java`, `CapacitySignalWakesTheEngineTest.java`, `SchedulerEngineBackoffTest.java`, `SchedulerEngineDeadlineGuardRegressionTest.java`, `SchedulerEngineDispatchTest.java`, `SchedulerEngineQueueSnapshotTest.java`, `SchedulerEngineRemoveAllForGateDisciplineTest.java`, `SchedulerEngineSwitchTest.java` |
| T, entrambe le code | `SchedulerConformanceTest.java`, `SchedulerModelTest.java`, `SchedulerSwitchRaceTest.java` |

**Consumatori e vincoli da verificare in J2**

- `platform/control-plane/src/main/java/it/unimib/datai/nanofaas/controlplane/service/{EngineInvocationEnqueuer,EngineSyncQueueGateway,EngineWorkloadMetricsSource,SchedulerConfiguration,SchedulerLifecycleAdapter}.java` e `R/T/AttemptCoordinatorTest.java`.
- `H/{EngineWorkloadMetricsTest,SchedulerCompositionTest,SchedulerStrategyConfigurationTest,SchedulerSwitchHttpTest}.java` e `H/service/{EngineInvocationEnqueuerTimingTest,EngineSyncQueueGatewaySettlementTest,RetryBackoffIntegrationTest}.java`.
- Sotto `platform/modules/<id>/src/test/java/it/unimib/datai/nanofaas/modules/` aggiornare `asyncqueue/{AsyncQueueConfigurationTest,PerFunctionSchedulingStrategyTest}.java`, `syncqueue/{SharedQueueSchedulingStrategyTest,SyncQueueRuntimeActivationRegressionTest,SyncQueueRuntimeLifecycleTest}.java` e `offload/oneshot/routing/{DelayedNeighborQueueE2eTest,RouletteQueueE2eTest}.java`.
- `H/architecture/{CoreArchitectureTest,ModuleBoundaryArchitectureTest}.java`, `platform/control-plane/api/src/test/java/it/unimib/datai/nanofaas/controlplaneapi/architecture/ControlPlaneApiPurityTest.java` e i file `architecture/ArchitectureTest.java` dei moduli async-queue, autoscaler, concurrency-control, deployment-provider/{container,containerd,k8s}, offload, runtime-config e sync-queue.

**Interfaces:** `SchedulerEngine implements AutoCloseable, SchedulerControl`. `EngineDispatch` espone `DispatchOwnership tryAcquire(SchedulingTicket ticket)`, `void submit(InvocationTask task)`, `void expired(InvocationTask task)`, `void removed(InvocationTask task)` e `void rejected(InvocationTask task, Throwable failure)`. `EngineReadiness` conserva `boolean runnable(FunctionGeneration generation)`. `SchedulerControl` mantiene `SchedulerSelection snapshot()` e `void switchTo(String strategy)`. `AttemptCoordinator`, `ExecutionRecord`, `RetryBackoff`, ammissione sync, capacità, `SchedulingTicketTest` e fixture del runtime rimangono in R. `SchedulerConfiguration`, `SchedulerLifecycleAdapter`, `EngineInvocationEnqueuer`, `EngineSyncQueueGateway` ed `EngineWorkloadMetricsSource` restano nell'host.

- [ ] **Step 1: Provare la separazione prima di spostare il codice.** Aggiungere `":scheduler", "platform/core/scheduler"` in D. Scrivere il test seguente inizialmente in R/T con import JUnit, AssertJ e ArchUnit già usati da `RuntimeArchitectureTest`.

```java
@Test
void schedulerOwnsPendingWorkAndHasNoRuntimeImplementation() {
    var origin = SchedulerEngine.class.getProtectionDomain().getCodeSource().getLocation();
    var classes = new ClassFileImporter().importUrl(origin);
    assertThat(classes.contain(SchedulerEngine.class.getName())).isTrue();
    assertThat(classes.contain(PendingWorkStore.class.getName())).isTrue();
    assertThat(SchedulerEngine.class.getPackageName()).isEqualTo("it.unimib.datai.nanofaas.scheduler");
    assertThat(classes.contain(AttemptCoordinator.class.getName())).isFalse();
    assertThat(classes).allMatch(c -> c.getPackageName().equals("it.unimib.datai.nanofaas.scheduler"));
    var runtime = new ClassFileImporter().importUrl(
            AttemptCoordinator.class.getProtectionDomain().getCodeSource().getLocation());
    assertThat(runtime.contain(AttemptCoordinator.class.getName())).isTrue();
    assertThat(runtime).noneMatch(c -> c.getPackageName().equals("it.unimib.datai.nanofaas.scheduler"));
}
```

- [ ] **Step 2: Osservare il rosso.** `./gradlew :execution-runtime:test --tests '*SchedulerArchitectureTest'` fallisce sul nome del package ancora uguale a `it.unimib.datai.nanofaas.execution`. Il test di D fallisce per il progetto mancante. Prima dello spostamento puntare il listener e l’opzione `--logging.level` di `RouletteQueueE2eTest` alla nuova categoria. Eseguire `./gradlew :control-plane-modules:offload:test --tests '*RouletteQueueE2eTest'` e osservare il fallimento per eventi mancanti.
- [ ] **Step 3: Creare la libreria.** Registrare `:scheduler` in `settings.gradle` e applicare `java-library` e la gestione delle versioni già in R. Dichiarare `api project(':execution-runtime-api')` e `implementation 'org.slf4j:slf4j-api'`. Spostare con `git mv` i nove file da R/M a S/M e dichiarare `package it.unimib.datai.nanofaas.scheduler;` in ciascuno. Aggiornare import, riferimenti qualificati, classi annidate, Javadoc e benchmark nell’inventario J2. Mantenere i nomi semplici e la visibilità attuale. Aggiungere `implementation project(':scheduler')` al control plane. I progetti async, sync e offload usano `testImplementation project(':scheduler')` per i test che istanziano il motore.
- [ ] **Step 4: Trasferire le suite senza indebolirle.** Spostare gli undici test elencati e il nuovo test in S/T con il package `it.unimib.datai.nanofaas.scheduler`. Importare `AttemptCoordinator` nel test di architettura e i collaboratori di `SchedulerModelTest` da `execution`, fra cui `AttemptFixtures`, `AttemptTransport` e `AttemptObserver`. Verificare anche la direzione inversa in `AttemptCoordinatorTest`. Per gli eventuali accessi package-private usare le fixture del proprietario, senza rendere pubblici dettagli implementativi. In S includere JUnit, launcher, AssertJ, Mockito, Awaitility, ArchUnit, Jackson e, per i soli test, `project(':execution-runtime')` e `testFixtures(project(':execution-runtime'))`. In R usare `testImplementation project(':scheduler')` per `AttemptCoordinatorTest`. Verificare che nessuna fixture di produzione o test dipenda dai test compilati dell'altro progetto.
- [ ] **Step 5: Conservare la selezione.** Trasferire da R a S la doppia condizione `findProject`, le due dipendenze di test non transitive e le tre esclusioni nominate nella tabella. Eseguire sempre i test con strategie locali. Rimuovere da R le eccezioni ArchUnit per le tre suite trasferite. Verificare le classi produttive di S per origine e vietare riferimenti a host, runtime concreto, Spring, Fabric8 e moduli. Affiancare il divieto di `it.unimib.datai.nanofaas.scheduler..` a quello di `execution..` nelle regole ArchUnit dei consumatori, preservando il controllo sul runtime. In `ModuleBoundaryArchitectureTest` coprire anche il prefisso `scheduler.`. In `syncqueue/architecture/ArchitectureTest.java` aggiornare sia `CORE_IMPLEMENTATION` sia i due nomi esatti in `COMPOSITION_TARGETS`, lasciando intatte le coppie per l’ammissione. Verificare in una copia temporanea che una dipendenza verso `scheduler.StrategyRegistry` da una classe di modulo fuori dalle eccezioni fallisca anche a livello ArchUnit.
- [ ] **Step 6: Rendere il vincolo eseguibile.** In `gradle/module-contracts.gradle` riusare `edges` e `reached` su configurazioni di produzione. Richiedere `edges[':scheduler'] == ([':execution-runtime-api'] as Set)`, vietare `:scheduler` tra le dipendenze raggiungibili dai moduli e dal runtime. Conservare il controllo dei contratti. In una copia temporanea aggiungere a turno `implementation project(':scheduler')` ad async e `implementation project(':execution-runtime')` a S. `./gradlew :verifyModuleContracts` deve fallire indicando origine e destinazione in entrambi i casi. Scartare solo le copie.
- [ ] **Step 7: Migrare i log e le regole statiche.** Dopo il trasferimento mantenere `LoggerFactory.getLogger(QueueObservation.class)` e impostare `it.unimib.datai.nanofaas.scheduler.QueueObservation: "OFF"` in `application.yml`, eliminando la chiave precedente. Ripetere `RouletteQueueE2eTest` a INFO per entrambi i percorsi e verificare una sola coppia `QUEUED`/`DISPATCH` per tentativo, stesso processo, tempi monotoni ordinati. Verificare anche l’assenza di eventi nella configurazione di default. Aggiornare `docs/testing/one-shot-roulette.md` con il nuovo logger e la limitazione NanoLab. Correggere in ProGuard anche i tipi di ritorno e `SchedulerSwitchException$Reason`. Ricondurre ogni segnalazione SpotBugs preesistente alla classe migrata, senza accettare nuovi difetti nella baseline.
- [ ] **Step 8: Riallineare il banco.** Esporre `:scheduler:printTestClasspath` con `testClasses` e classpath delle strategie. Adeguare `run.sh` per verificare `scheduler/build/classes/java/{main,test}`, invalidare la cache precedente e verificare i jar. Mantenere il vecchio task di R per gli altri utilizzatori. Compilare il banco senza avviare misure.

```sh
./gradlew :scheduler:testClasses :execution-runtime:testClasses :control-plane:testClasses
CP="$(./gradlew -q :scheduler:printTestClasspath)"
javac -cp "$CP" -d "$(mktemp -d)" docs/experiments/scheduler-switching-2026-09/SchedulerSwitchBenchmark.java
```

- [ ] **Step 9: Verificare il verde e le corse.** Confrontare l'unione degli XML JUnit di R e S con J1 per classe e metodo, mappando il vecchio package sul nuovo per le sole undici suite migrate e contando separatamente il nuovo test di architettura. Ogni caso precedente deve comparire una volta a parità di selezione. Controllare `aPreparationThatOutrunsItsBudgetFailsBeforeTheCommit`, `aPendingSetBeyondTheRebuildCapIsRefusedBeforeTheCommit` e `claimThenSwitchThenLeaseAcquired_leaseIsReleasedAndTheTicketReachesTheNewIndexExactlyOnce`. Restano 10 000 ticket e 50 ms di budget con clock di test, nessun nuovo timer reale. Riesaminare gate, generazione, lease, retry e drain fisico secondo ADR 238.

```sh
./gradlew -p tools/build-tests test --tests '*RepositoryModuleDescriptorsTest'
./gradlew :scheduler:test :execution-runtime:test :execution-runtime:verifyNoForbiddenDependencies :verifyModuleContracts --rerun-tasks
./gradlew :scheduler:dependencies --configuration runtimeClasspath
./gradlew :control-plane-modules:async-queue:test :control-plane-modules:sync-queue:test :control-plane-modules:offload:test
```

- [ ] **Step 10: Verificare i consumatori e i riferimenti residui.** Eseguire da un worktree pulito con il grafo completo. Le verifiche devono passare. L’ultimo comando deve restituire zero corrispondenze (codice 1 di `git grep`). Controllare anche le stringhe composte nelle regole ArchUnit.

```sh
./gradlew :control-plane-api:test :control-plane:test --tests '*ArchitectureTest' --tests '*Engine*Test' --tests '*RetryBackoffIntegrationTest'
./gradlew releaseChecks deadCodePublic
git grep -nE 'nanofaas[./]execution[./](SchedulerEngine|SchedulerSwitchException|StrategyRegistry|EngineDispatch|EngineReadiness|EngineQueueSnapshot|PendingEntry|PendingWorkStore|QueueObservation)' -- platform config scripts deploy docs/experiments/scheduler-switching-2026-09/SchedulerSwitchBenchmark.java
```

- [ ] **Step 11: Commit dopo i controlli globali.**

```sh
git add settings.gradle gradle/module-contracts.gradle tools/build-tests/src/test platform/core/{scheduler,execution-runtime} platform/control-plane/build.gradle platform/modules/{async-queue,sync-queue,offload}/build.gradle
git add -u -- platform/control-plane/src platform/control-plane/api/src/test platform/modules config/proguard/reviewed-usage.pro config/spotbugs/baseline.xml
git add docs/experiments/scheduler-switching-2026-09/{run.sh,SchedulerSwitchBenchmark.java} docs/testing/one-shot-roulette.md
git commit -m "Extract the scheduling engine and its tests into a core library"
```

<a id="j3"></a>
### Task 3: Collegare le prove del core alle ricette server

**Files:** `scripts/verify-java-selection.py`, `build.gradle`, `platform/core/scheduler/build.gradle`.

**Interfaces:** Il plugin 0.1.7 osserva `:execution-runtime:test` ma non conosce il nuovo progetto. Estendere nel consumer il task `:verifyRecipeModules` e preservare la catena `stageRecipe`, `assembleRecipe` e il percorso autonomo `verifyRecipeCli`.

- [ ] **Step 1: Scrivere la prova negativa.** Nel caso `core` di `verify` dopo una prima build valida, aggiungere il seguente controllo. Eseguire anche `assembleRecipeCli -x :scheduler:test` nella stessa copia, con successo atteso.

```python
skipped = subprocess.run([*gradle, "assembleRecipe", "-x", ":scheduler:test"],
                         cwd=root, text=True, capture_output=True)
output = skipped.stdout + skipped.stderr
assert skipped.returncode != 0 and ":scheduler:test" in output and "no successful" in output, output
```

- [ ] **Step 2: Verificare il rosso.** `python3 scripts/verify-java-selection.py core --max-workers=3 --console=plain` oggi permette di escludere il nuovo task. Il fallimento deve provenire dall'asserzione, con il progetto già registrato.
- [ ] **Step 3: Collegare la verifica.** In `build.gradle` usare `tasks.matching { it.name == 'verifyRecipeModules' }.configureEach` per coprire la registrazione tardiva. Far dipendere il task server da `:scheduler:test` e verificare in `doLast` che nell'invocazione corrente si sia concluso con successo almeno un test della suite `it.unimib.datai.nanofaas.scheduler.PendingWorkStoreTest`. Riutilizzare il criterio del plugin con `TestListener.afterTest` e `TestResult.ResultType.SUCCESS`. Escludere riuso di cache e `UP-TO-DATE` per il task quando si verifica una ricetta server. Conservare il comportamento incrementale negli altri casi. Fallire con `:scheduler:test — no successful PendingWorkStoreTest cases` in assenza di prova. Evitare di leggere vecchi XML. Lasciare `verifyModuleContracts` come verifica del grafo.
- [ ] **Step 4: Provare i casi limite nella copia temporanea.** Dopo il caso `-x`, provare `assembleRecipe` con il sottoalbero `S/src/test` temporaneamente rinominato e poi con tutti i test disabilitati tramite `exclude '**/*'` in `S/build.gradle`. Ripristinare ogni fixture in `finally`. Verificare che entrambe le build falliscano per l'assenza di prove e che una nuova build regolare passi. Aggiungere una dipendenza vietata a S nella copia e accertare che fallisca anche `:verifyModuleContracts`. Lasciare intatto il caso `fork` del plugin.
- [ ] **Step 5: Verificare il verde.** I due comandi devono concludersi con codice 0 inclusi i fallimenti attesi interni. Controllare che il caso CLI esegua i controlli CLI già esistenti senza richiedere lo scheduler.

```sh
python3 scripts/verify-java-selection.py core --max-workers=3 --console=plain
python3 scripts/verify-java-selection.py fork --max-workers=3 --console=plain
```

- [ ] **Step 6: Commit dopo i controlli globali.**

```sh
git add build.gradle platform/core/scheduler/build.gradle scripts/verify-java-selection.py
git commit -m "Require scheduler test evidence in Java server recipes"
```

<a id="j4"></a>
### Task 4: Verificare le combinazioni e chiudere la migrazione

**Files:** `scripts/verify-java-selection.py`, `.github/workflows/selected-java-modules.yml`, `docs/architecture/module-boundaries-and-layout.md`. Eseguire `H/{CoreOnlyApiTest,SchedulerCompositionTest,SchedulerStrategyConfigurationTest,SchedulerSwitchContractGateTest,SchedulerSwitchHttpTest,SchedulerSwitchInvocationEquivalenceTest,EngineWorkloadMetricsTest}.java` e le suite dei moduli.

**Interfaces:** `verify(case, root, flags)` legge `CASES` e alimenta le copie sparse, `distribution.json` rende osservabili `requestedModules`, `effectiveModules`, `moduleSources` e `coreVersion`. Lo scheduler è una libreria strutturale Java anche con zero strategie.

- [ ] **Step 1: Dimostrare la lacuna.** `python3 scripts/verify-java-selection.py async-only` deve inizialmente fallire per selezione sconosciuta. Aggiungere al dizionario e alla matrice CI le tre righe seguenti, conservando core, fork, container, containerd e k8s.

```python
"async-only": ["async-queue"],
"sync-only": ["sync-queue"],
"queues": ["async-queue", "sync-queue", "runtime-config"],
```

- [ ] **Step 2: Controllare i test effettivamente eseguiti.** Nella copia pulita, dopo `assembleRecipe` e prima delle mutazioni J3, leggere gli XML di `platform/core/scheduler/build/test-results/test/TEST-*.xml`. Contare solo i `testcase` senza `skipped`, `failure` o `error`. La suite base è sempre presente, le tre suite reali compaiono solo insieme alle due code. Verificare inoltre gli ID esatti dei moduli interni contro la selezione, mantenendo l'identità qualificata per gli esterni.

```python
from xml.etree import ElementTree

results = root / "platform/core/scheduler/build/test-results/test"
passed_classes = {
    node.attrib["classname"].rsplit(".", 1)[-1].split("$", 1)[0]
    for xml in results.glob("TEST-*.xml")
    for node in ElementTree.parse(xml).iter("testcase")
    if all(node.find(tag) is None for tag in ("skipped", "failure", "error"))
}
assert "PendingWorkStoreTest" in passed_classes
both = {"async-queue", "sync-queue"}.issubset(selected)
for suite in ("SchedulerConformanceTest", "SchedulerModelTest", "SchedulerSwitchRaceTest"):
    assert (suite in passed_classes) == both, (case, suite, passed_classes)
```

- [ ] **Step 3: Eseguire la matrice.** Verificare assenza fisica dei moduli omessi, isolamento della cartella malformata, versione core per i moduli interni, versioni e revisioni dei due esterni. Per il caso di entrambe le code controllare che le tre suite non vengano escluse per errore.

```sh
for selection in core async-only sync-only queues fork container containerd k8s
do
  python3 scripts/verify-java-selection.py "$selection" --max-workers=3 --console=plain || exit 1
done
./gradlew :control-plane:test --tests '*Scheduler*' --tests '*CoreOnlyApiTest' --tests '*EngineWorkloadMetricsTest' --tests '*StrategyIndependenceApiTest'
./gradlew :control-plane-modules:runtime-config:test :nanofaas-cli:test
./gradlew test
```

- [ ] **Step 4: Confrontare con Rust e documentare.** Verificare con gli XML che le prove HTTP parametrizzate siano attive nel profilo corretto. Annotare in `module-boundaries-and-layout.md` i proprietari dei test, le dipendenze consentite e i comandi core/code. Produrre una tabella con SHA, profilo, prove eseguite, escluse e causa di ogni esclusione per P1–P5 del piano Rust. Distinguere le prove su componenti dalle risposte HTTP. Se emerge un cambiamento del percorso critico, separarlo dal refactoring e applicare il protocollo NanoLab dell'ADR 238 prima di accettarlo.
- [ ] **Step 5: Commit dopo i controlli globali.**

```sh
git add .github/workflows/selected-java-modules.yml scripts/verify-java-selection.py docs/architecture/module-boundaries-and-layout.md
git commit -m "Exercise scheduler boundaries across selected Java recipes"
```

## Adeguamento successivo di NanoLab

- [ ] Nella PR Java segnalare la nuova categoria `it.unimib.datai.nanofaas.scheduler.QueueObservation`. Le configurazioni che abilitano esclusivamente il vecchio logger possono perdere i tempi di permanenza in coda per tentativo. Trattare i valori assenti come dati mancanti.
- [ ] In un intervento successivo nel repository NanoLab aggiornare la categoria a INFO, verificare la raccolta degli eventi correlati e ripetere la calibrazione prevista per la configurazione di logging. Registrare gli SHA delle due applicazioni e la configurazione usata prima di confrontare le misure. Questa attività rimane esterna alla PR Java.

## Consegna

- [ ] Confrontare con `origin/main` tramite GitNexus `detect_changes(scope: "compare", base_ref: "origin/main")` e `git diff --stat origin/main...HEAD`. Controllare anche configurazione delle immagini e assenza di output generati nel diff.
- [ ] Una sola PR Java dopo la verifica locale. Riportare errori ambientali o suite mancanti come tali, seguire la CI e correggere i fallimenti prima di dichiarare conclusa la migrazione.
- [ ] In caso di regressione isolare il primo commit responsabile. Ripristinare in ordine inverso gli interventi dipendenti sul branch di lavoro, preservando la storia e i file altrui. Nessun aggiornamento del plugin o dei moduli esterni richiesto.
