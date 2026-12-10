# Piano di implementazione della divisione dei contratti del control plane

> **Per l’esecuzione** — usare `superpowers:subagent-driven-development` (consigliato) o `superpowers:executing-plans` per un task alla volta. I passi usano caselle (`- [ ]`) per il tracciamento.

**Obiettivo** — dividere `control-plane-spi` in `control-plane-spi` (punti di aggancio), `control-plane-api` (servizi del core) e `runtime-config-api` (contratto di `runtime-config`), con librerie che contengono solo contratti.

**Architettura** — nuovi progetti Gradle in `platform/libs`, package rinominati per libreria, implementazioni spostate nel core o in `execution-runtime`, regole ArchUnit nei test delle librerie e un test di coerenza tra `build.gradle` e descrittori in `tools/build-tests`.

**Tecnologie** — Java 25, Gradle Wrapper, Spring Boot, JUnit 5, ArchUnit 1.5.1, plugin `io.github.nanofaas.build` 0.1.4.

**Specifica** — [Divisione dei contratti del control plane Java](../specs/2026-12-10-control-plane-contract-split-design.md).

## Vincoli globali

- `control-plane-spi`: package `it.unimib.datai.nanofaas.controlplanespi.<area>`; dipende solo da `common`, reactor-core, slf4j.
- `control-plane-api`: `platform/libs/control-plane-api`, package `it.unimib.datai.nanofaas.controlplaneapi.<area>`, `api project(':control-plane-spi')`.
- `runtime-config-api`: `platform/libs/runtime-config-api`, package `it.unimib.datai.nanofaas.runtimeconfigapi`.
- Mai `control-plane-spi → control-plane-api` né `→ runtime-config-api`.
- Le tre librerie contengono solo interfacce, record, enum ed eccezioni; un’interfaccia può avere metodi statici solo se è `sealed`.
- Ogni progetto dichiara solo le librerie di cui usa tipi; i provider (`k8s-`, `container-`, `containerd-deployment-provider`) dichiarano in produzione solo `control-plane-spi`.
- Nessun cambiamento agli artefatti di produzione degli SDK; nessuna nuova eccezione ArchUnit; comportamento a runtime invariato.
- Il core usa un `X-api` solo in modo facoltativo.
- Ogni commit compila con `./gradlew compileJava compileTestJava -PcontrolPlaneModules=all`.

## Focus della revisione

1. **Selezione `none`**: senza moduli il core deve avviarsi; i default che oggi arrivano da metodi statici delle interfacce (`noOp()`, `unavailable()`, `fixed()`, `unprotected()`) devono restare disponibili nel core. Fissato nel Task 1, passo 5.
2. **Immagine nativa**: metadati di reachability con nomi vecchi falliscono solo a runtime nativo. Fissato nel Task 5, passo 6.
3. **Regole ProGuard e SpotBugs con nomi vecchi**: smettono di agire senza errori. Fissato dalla ricerca dei nomi vecchi nei Task 3 e 4 e da `releaseChecks` nel Task 5.
4. **File `META-INF/spring/*.imports` e bean mancanti in una selezione particolare**: fissato dall’avvio dei jar `none`, default e `all` nel Task 5.
5. **`QueuedInputLease` chiuso da due thread**: il rilascio deve avvenire una sola volta. Fissato nel Task 1, passo 1.

---

### Task 1: Implementazioni fuori da `control-plane-spi`

**Files:**
- Modify: in `platform/libs/control-plane-spi/src/main/java/it/unimib/datai/nanofaas/controlplane/`: `offload/OffloadGateway.java`, `service/InvocationEnqueuer.java`, `sync/SyncQueueGateway.java`, `registry/ImageValidator.java`, `deployment/DeploymentWakeUpControl.java`, `sync/SyncQueueConfigSource.java`, `service/RetryScheduler.java`, `capacity/QueuedInputLease.java`
- Delete: `offload/NoOpOffloadGateway.java`, `service/NoOpInvocationEnqueuer.java`, `sync/NoOpSyncQueueGateway.java`, `scheduler/SchedulerLifecycleSupport.java` (stessa radice)
- Create: `scheduler/SchedulerExecutors.java` (stessa radice; si sposta nel Task 3)
- Create nel core (`platform/control-plane/src/main/java/it/unimib/datai/nanofaas/controlplane/`): `offload/NoOpOffloadGateway.java`, `service/NoOpInvocationEnqueuer.java`, `sync/NoOpSyncQueueGateway.java`, `registry/NoOpImageValidator.java`, `deployment/UnprotectedDeploymentWakeUpControl.java`, `sync/FixedSyncQueueConfigSource.java`, `service/UnavailableRetryScheduler.java`, `scheduler/BoundedSchedulerExecutors.java`
- Create: `platform/libs/execution-runtime/src/main/java/it/unimib/datai/nanofaas/controlplane/execution/ReleaseOnceQueuedInputLease.java`
- Modify: `platform/modules/concurrency-control/src/main/java/.../ConcurrencyGovernor.java`, `ConcurrencyControlConfiguration.java`; ogni chiamante dei metodi statici rimossi (core main e test, `ServiceFixtures`, test di `execution-runtime` e `k8s-deployment-provider`)
- Test: `platform/libs/execution-runtime/src/test/java/.../execution/ReleaseOnceQueuedInputLeaseTest.java`, `platform/control-plane/src/test/java/.../scheduler/BoundedSchedulerExecutorsTest.java`

**Interfaces:**
- Produces: `public interface QueuedInputLease extends AutoCloseable { @Override void close(); }`
- Produces: `public interface SchedulerExecutors { ExecutorService newBoundedExecutor(String threadNamePrefix, int corePoolSize, int maxPoolSize, int queueCapacity); void shutdown(ExecutorService executor, Logger log, String componentName); }`
- Produces: `public final class ReleaseOnceQueuedInputLease implements QueuedInputLease` con costruttore `(Runnable release)`.
- Produces: `public final class BoundedSchedulerExecutors implements SchedulerExecutors`, pubblicata come bean `@ConditionalOnMissingBean` da una configurazione del core sempre attiva, indipendente dai moduli.
- Produces: le sette classi del core sopra, ciascuna con lo stesso comportamento del metodo statico che sostituisce; `NoOp*Gateway`/`NoOpInvocationEnqueuer`/`NoOpImageValidator`/`UnavailableRetryScheduler`/`UnprotectedDeploymentWakeUpControl` espongono `public static final ... INSTANCE`; `FixedSyncQueueConfigSource` ha costruttore `(SyncQueueRuntimeDefaults defaults)`.

- [ ] **Passo 1: Scrivere i test che falliscono**

```java
// ReleaseOnceQueuedInputLeaseTest
@Test void closeReleasesOnce() { var n = new AtomicInteger(); var lease = new ReleaseOnceQueuedInputLease(n::incrementAndGet); lease.close(); lease.close(); assertEquals(1, n.get()); }
@Test void concurrentCloseReleasesOnce() throws Exception { /* 8 thread, latch comune, ciascuno chiama close(); */ assertEquals(1, n.get()); }
// BoundedSchedulerExecutorsTest
@Test void threadsAreNamedAndDaemon() { /* newBoundedExecutor("gov", 1, 1, 1): il primo task vede nome "gov-1" e isDaemon()==true */ }
@Test void rejectsWhenQueueIsFull() { /* (p,1,1,1): un task bloccato + uno in coda; il terzo submit lancia RejectedExecutionException */ }
@Test void shutdownTerminatesAndToleratesNull() { /* shutdown(null, log, "x") non lancia; dopo shutdown(executor,...) executor.isTerminated() */ }
```

- [ ] **Passo 2: Verificare che falliscano** — `./gradlew :execution-runtime:test --tests '*ReleaseOnceQueuedInputLeaseTest' :control-plane:test --tests '*BoundedSchedulerExecutorsTest'` → errore di compilazione (classi assenti).

- [ ] **Passo 3: Implementare** — corpi copiati dalle implementazioni rimosse (`SchedulerLifecycleSupport`, `QueuedInputLease`, `NoOp*`, lambda dei metodi statici). `ConcurrencyGovernor` riceve `SchedulerExecutors` dal costruttore (nuovo ultimo parametro dei costruttori pubblici) e `ConcurrencyControlConfiguration` passa il bean; i test di `concurrency-control` usano `new BoundedSchedulerExecutors()`. Nei test di `execution-runtime` e `k8s-deployment-provider`, che non vedono il core, sostituire i metodi statici con lambda locali.

- [ ] **Passo 4: Verificare** — `./gradlew test -PcontrolPlaneModules=all --continue` (escluso `tools/build-tests` su macOS, vedi Task 2) → PASS.

- [ ] **Passo 5: Selezione `none`** — `./gradlew :control-plane:test -PcontrolPlaneModules=none --tests '*CoreOnlyApiTest' --tests '*CoreArchitecture*'` → PASS; `./gradlew :control-plane:bootJar -PcontrolPlaneModules=none`, avvio con `--server.port=0 --management.server.port=0` → log `Started ControlPlaneApplication`.

- [ ] **Passo 6: Commit** — `git commit -m "Move implementations out of the control-plane SPI"`

### Task 2: `runtime-config-api` e coerenza dei requisiti dei moduli

**Files:**
- Create: `platform/libs/runtime-config-api/build.gradle`, voce in `settings.gradle` (`include('runtime-config-api'); project(':runtime-config-api').projectDir = file('platform/libs/runtime-config-api')`)
- Move: `RuntimeConfigExtension`, `PreparedRuntimeConfigExtension`, `PreparedRuntimeConfigChange` da `control-plane-spi` (`controlplane.config`) a `platform/libs/runtime-config-api/src/main/java/it/unimib/datai/nanofaas/runtimeconfigapi/`
- Modify: `build.gradle` di `runtime-config`, `forecasting`, `sync-queue` (`implementation project(':runtime-config-api')`) e gli import
- Modify: `platform/modules/sync-queue/module.properties` (`requires.weak=runtime-config`), `platform/modules/offload/module.properties` (`requires.weak=forecasting,p2p-discovery`)
- Test: `tools/build-tests/src/test/java/it/unimib/datai/nanofaas/gradle/RepositoryModuleDescriptorsTest.java`

**Interfaces:**
- Produces: package `it.unimib.datai.nanofaas.runtimeconfigapi` con i tre tipi invariati.
- Produces: mappa libreria → modulo proprietario usata dal test: `forecasting-api → forecasting`, `p2p-api → p2p-discovery`, `runtime-config-api → runtime-config`.

- [ ] **Passo 1: Scrivere il test che fallisce** — in `RepositoryModuleDescriptorsTest`:

```java
@Test
void moduleApiDependenciesAreDeclaredRequirements() throws IOException {
    // Per ogni platform/modules/<m>/build.gradle: le righe api/implementation/compileOnly
    // project(':<lib>') con <lib> nella mappa e proprietario != <m> richiedono che il
    // descrittore di <m> contenga il proprietario in strongRequirements() o weakRequirements().
    // Le configurazioni test* sono ignorate.
    assertThat(violations).isEmpty();   // violations: "modulo -> lib (proprietario)"
}
```

- [ ] **Passo 2: Verificare che fallisca** — `./gradlew -p tools/build-tests test --tests '*RepositoryModuleDescriptorsTest'` → FAIL con `offload -> forecasting-api (forecasting)` e `offload -> p2p-api (p2p-discovery)`; dopo lo spostamento dei tipi anche `sync-queue -> runtime-config-api (runtime-config)`.

- [ ] **Passo 3: Implementare** — creare la libreria (stesso schema di `forecasting-api`; dipendenze solo quelle richieste dalle firme dei tre tipi), spostare i tipi, aggiornare import e dipendenze, aggiornare i due descrittori.

- [ ] **Passo 4: Verificare** — il test del passo 1 → PASS; `./gradlew :control-plane-modules:runtime-config:test :control-plane-modules:forecasting:test :control-plane-modules:sync-queue:test :control-plane-modules:offload:test -PcontrolPlaneModules=all` → PASS. Su macOS `WarmEchoAotTest` fallisce comunque (immagine nativa su host non Linux): non è una regressione.

- [ ] **Passo 5: Commit** — `git commit -m "Add runtime-config-api and declare module API requirements"`

### Task 3: `control-plane-api` con i servizi del core

**Files:**
- Create: `platform/libs/control-plane-api/build.gradle` (`api project(':control-plane-spi')`, `api 'org.slf4j:slf4j-api'`, `api 'io.projectreactor:reactor-core'` solo se una firma lo richiede), voce in `settings.gradle`
- Move in `it.unimib.datai.nanofaas.controlplaneapi.<area>`: `capacity`: `AdmissionLimitsControl`, `CapacityView`, `DispatchCapacity`; `deployment`: `DeploymentWakeUpControl`, `ManagedDeploymentTarget`, `ReplicaObservation`; `registry`: `FunctionCatalogView`, `ManagedReplicaControl`, `RegisteredFunction`, `ReplicaControlLease`, `ReplicaQuiesceToken`, `DeploymentMetadata`, `ReplicaOwnershipException`; `scheduler`: `InvocationDispatch`, `QueueLifecycle`, `SchedulerControl`, `SchedulerSelection`, `SchedulerExecutors`; `service`: `InvocationEnqueuer`, `InvocationObservations`, `RetryScheduler`; `sync`: `SyncQueueGateway`, `SyncQueueRejectReason`, `SyncQueueRejectedException`; `offload`: `OffloadMeters`
- Modify: `implementation project(':control-plane-api')` in `platform/control-plane`, `execution-runtime` (`api` se i tipi compaiono nelle sue firme pubbliche), `async-queue`, `autoscaler`, `concurrency-control`, `forecasting`, `offload`, `p2p-discovery`, `runtime-config`, `sync-queue`; `testImplementation` in `container-deployment-provider`, `k8s-deployment-provider` e `sdks/java` se i loro test lo richiedono. Nessuna voce di produzione nei provider; in `sdks/java` cambiano solo dipendenze e import di test.
- Modify: ogni import e ogni stringa con i nomi completi dei 25 tipi (core, moduli, librerie, test, `config/proguard`, `config/spotbugs`, `META-INF`, metadati nativi, documenti).

**Interfaces:**
- Consumes: `SchedulerExecutors` dal Task 1.
- Produces: i 25 tipi con nome semplice invariato nei package `controlplaneapi.<area>`.

- [ ] **Passo 1: Spostare tipi e dipendenze** (refactoring senza nuovo comportamento: la rete di sicurezza sono i test esistenti).

- [ ] **Passo 2: Nessun nome vecchio**

```bash
git grep -n -E 'it[.]unimib[.]datai[.]nanofaas[.]controlplane[.](capacity|config|deployment|offload|queue|registry|scheduler|service|sync)[.](AdmissionLimitsControl|CapacityView|DispatchCapacity|DeploymentWakeUpControl|ManagedDeploymentTarget|ReplicaObservation|FunctionCatalogView|ManagedReplicaControl|RegisteredFunction|ReplicaControlLease|ReplicaQuiesceToken|DeploymentMetadata|ReplicaOwnershipException|InvocationDispatch|QueueLifecycle|SchedulerControl|SchedulerSelection|SchedulerExecutors|InvocationEnqueuer|InvocationObservations|RetryScheduler|SyncQueueGateway|SyncQueueRejectReason|SyncQueueRejectedException|OffloadMeters)\b' -- ':!docs/superpowers' ':!docs/experiments'
```
Atteso: nessuna riga.

- [ ] **Passo 3: Verificare** — `./gradlew test -PcontrolPlaneModules=all --continue` → PASS (salvo `WarmEchoAotTest` su macOS); `./gradlew :control-plane:test --tests '*CoreArchitecture*' --tests '*ModuleBoundaryArchitectureTest' -PcontrolPlaneModules=all` → PASS.

- [ ] **Passo 4: Commit** — `git commit -m "Add control-plane-api for core services"`

### Task 4: Package `controlplanespi` per i punti di aggancio

**Files:**
- Move in `it.unimib.datai.nanofaas.controlplanespi.<area>`: `deployment`: `ManagedDeploymentProvider`, `ImageInventorySource`, `ImageInventory`, `ManagedTargetResolution`, `ManagedInvocationTarget`, `ProvisionResult`, `ReplicaAdmissionToken`, `ReplicaStatus`, `PartialDeprovisionException`; `registry`: `ImageValidator`, `ImageValidationException`, `FunctionRegistrationListener`; `scheduler`: `SchedulingStrategy`, `SchedulingIndex`, `SchedulingTicket`, `TicketId`, `InvocationTask`, `InvocationKind`; `capacity`: `FunctionGeneration`, `DispatchOwnership`, `QueuedInputLease`, `QueueFullException` (da `controlplane.queue`), `InvocationQuotaExceededException`; `sync`: `SyncQueueConfigSource`, `SyncQueueRuntimeDefaults` (da `controlplane.config`); `offload`: `OffloadGateway`, `OffloadContext`, `OffloadTrigger`, `PlannedInvocationRoute`, `PlannedRemoteResult`, `OffloadFailedException`, `PlannedRouteRejectedException`
- Move: i test di `control-plane-spi` (`SpiPurityTest`, `ImageInventoryTest`) in `controlplanespi.architecture` e `controlplanespi.deployment`
- Modify: import e stringhe come nel Task 3; le regole e i commenti che citano la condivisione dei package tra core e SPI (`ArchitectureTest` di `concurrency-control`, `RuntimeArchitectureTest`, il commento in `execution-runtime/build.gradle`) tornano a descrivere package distinti.

**Interfaces:**
- Produces: i 32 tipi con nome semplice invariato nei package `controlplanespi.<area>`; nessun tipo resta in `it.unimib.datai.nanofaas.controlplane..` dentro `platform/libs/control-plane-spi/src/main`.

- [ ] **Passo 1: Spostare tipi e test.**

- [ ] **Passo 2: Nessun nome vecchio** — stesso comando del Task 3 con l’alternanza dei 32 tipi; inoltre `find platform/libs/control-plane-spi/src/main/java/it/unimib/datai/nanofaas/controlplane` → la cartella non esiste. Atteso: nessuna riga.

- [ ] **Passo 3: Verificare** — come Task 3, passo 3.

- [ ] **Passo 4: Commit** — `git commit -m "Rename control-plane SPI packages"`

### Task 5: Regole sulle librerie di contratto, documentazione e collaudo

**Files:**
- Create: `platform/libs/control-plane-spi/src/testFixtures/java/it/unimib/datai/nanofaas/controlplanespi/architecture/ContractRules.java` (plugin `java-test-fixtures` nel `build.gradle` della SPI)
- Modify: `platform/libs/control-plane-spi/src/test/java/.../controlplanespi/architecture/SpiPurityTest.java`
- Create: `platform/libs/control-plane-api/src/test/java/it/unimib/datai/nanofaas/controlplaneapi/architecture/ApiPurityTest.java`, `platform/libs/runtime-config-api/src/test/java/it/unimib/datai/nanofaas/runtimeconfigapi/RuntimeConfigApiPurityTest.java`
- Modify: `build.gradle` di `control-plane-api` e `runtime-config-api` (`testImplementation(testFixtures(project(':control-plane-spi')))` e ArchUnit 1.5.1)
- Modify: `RepositoryModuleDescriptorsTest` (dipendenze di produzione dei provider e delle librerie di contratto)
- Modify: `docs/control-plane.md` (mappa librerie → package → direzione), README dei moduli che citano i package

**Interfaces:**
- Produces: `public static ArchRule onlyContracts()` in `ContractRules`: le classi sono interfacce, record, enum o sottotipi di `Throwable`; un’interfaccia non `sealed` non dichiara metodi statici.
- Produces: whitelist delle dipendenze, sullo schema di `SpiPurityTest`: `control-plane-api` → proprio artefatto, artefatto SPI, `common`, `java..`, `javax..`, reactor, slf4j; `runtime-config-api` → proprio artefatto e solo ciò che le sue firme usano.

- [ ] **Passo 1: Scrivere i test**

```java
// in ciascuna PurityTest
@Test void holdsOnlyContracts() { ContractRules.onlyContracts().check(libraryClasses); }
// fixture nella SPI: final class ConcreteHelper { void work() {} }, interface WithFactory { static WithFactory make() { return () -> {}; } void run(); }
@Test void rejectsConcreteClasses() { assertTrue(ContractRules.onlyContracts().evaluate(importClasses(ConcreteHelper.class)).hasViolation()); }
@Test void rejectsStaticFactoriesOnPlainInterfaces() { assertTrue(ContractRules.onlyContracts().evaluate(importClasses(WithFactory.class)).hasViolation()); }
@Test void acceptsSealedInterfaceFactories() { ContractRules.onlyContracts().check(importClasses(ReplicaObservation.class /* e i record permessi */)); }
// ApiPurityTest: whitelist + fixture che usa un tipo esterno → violazione (come rejectsForeignTypesInTheControlplaneNamespace)
// RepositoryModuleDescriptorsTest
@Test void providersCompileOnlyAgainstTheSpi() { /* nessuna riga non-test project(':control-plane-api') o (':runtime-config-api') nei build.gradle dei tre provider */ }
@Test void contractLibrariesDependOnlyOnContracts() { /* spi: solo :common; api: solo :control-plane-spi (e :common); runtime-config-api: al più :control-plane-spi */ }
```

- [ ] **Passo 2: Verificare** — `./gradlew :control-plane-spi:test :control-plane-api:test :runtime-config-api:test` e `./gradlew -p tools/build-tests test --tests '*RepositoryModuleDescriptorsTest'` → PASS (le regole valgono già dopo i Task 1–4; i test sulle fixture dimostrano che le regole falliscono quando servono).

- [ ] **Passo 3: Documentazione** — `docs/control-plane.md`: tabella delle tre librerie con package, contenuto e direzione (`-spi`: contratti che i moduli rispettano per essere usati dal core; `X-api`: funzionalità esposte a terzi), regola `requires` per chi usa un `X-api`, uso facoltativo da parte del core.

- [ ] **Passo 4: Collaudo della CI** — `./gradlew test --continue`, `./gradlew releaseChecks -PcontrolPlaneModules=all --continue`, le due combinazioni di `concurrency-control` di `.github/workflows/gitops.yml` → PASS.

- [ ] **Passo 5: Avvio dei jar** — `bootJar` con selezione `none`, default e `all`; ciascuno avviato con porte 0 → `Started ControlPlaneApplication`, nessun `APPLICATION FAILED TO START`.

- [ ] **Passo 6: Build nativa** — `./gradlew :control-plane:nativeCompile -PcontrolPlaneModules="$(sed -n 's/^nativeControlPlaneModules=//p' gradle.properties)"` → binario prodotto; avviato con porte libere → risponde su `/actuator/health` con stato `UP`.

- [ ] **Passo 7: Commit** — `git commit -m "Enforce contract-only libraries and document the split"`
