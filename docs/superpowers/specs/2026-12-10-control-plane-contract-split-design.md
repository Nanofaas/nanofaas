# Divisione dei contratti del control plane Java

## Scopo

La piattaforma deve restare manutenibile mentre crescono i moduli. Ogni
componente pubblica il proprio contratto in una libreria dedicata, così un
consumatore futuro trova già il punto d’accesso e le dipendenze sono visibili
nel `build.gradle`. Le librerie di contratto contengono solo contratti: nessuna
implementazione di funzionalità.

Questo documento copre il primo passo: dividere `control-plane-spi`, che oggi
mescola due direzioni opposte.

- **Punti di aggancio**: interfacce che il core chiama e i moduli implementano
  (provider, strategie di coda, offload, listener di registrazione).
- **Servizi del core**: interfacce che il core implementa e i moduli chiamano
  (catalogo, controllo delle repliche, osservazioni, capacità, accodamento).

In più `control-plane-spi` contiene `RuntimeConfigExtension`, con cui gli
altri moduli usano la funzionalità di `runtime-config` (parametri modificabili a
caldo) e che il core non usa, e alcune
implementazioni (`NoOp*`, `QueuedInputLease`, `SchedulerLifecycleSupport`).

## Convenzione generale (contesto, fuori ambito qui)

- Direzione dei contratti. Una `-spi` stabilisce i contratti che i moduli
  devono rispettare per essere usati dal core; esiste solo per il core. Una
  `X-api` espone a terzi le funzionalità di `X`; chi usa `X` lo fa solo
  tramite `X-api`. Se per usare una funzionalità il terzo deve fornire
  un’implementazione (per esempio un’estensione di `runtime-config`),
  quell’interfaccia fa parte di `X-api`.
- Il core può usare un `X-api` solo in modo facoltativo (bean ricevuto con
  `ObjectProvider` o `@Nullable`), con un comportamento definito quando il
  modulo manca; mai come dipendenza obbligatoria, perché il core deve
  funzionare senza moduli. Oggi il core non usa nessun `X-api`.
- Una sola libreria `X-api` per ogni modulo. Il contenuto: interfacce e tipi di dati
  (record, enum, eccezioni) e al più controlli di validità nei costruttori. Il
  modulo implementa; l’implementazione arriva a runtime come bean. Chi usa
  `X-api` dichiara `requires.strong=X` o `requires.weak=X`.
- Per i moduli che oggi nessuno chiama, il contratto espone in sola lettura ciò
  che il modulo già calcola; nessun comando nuovo.
- In Rust ogni modulo avrà una facciata `X::api` (`pub use` di tipi e funzioni,
  trait solo dove le implementazioni sono più d’una), imposta dal checker
  architetturale. È un progetto separato.

## Obiettivi

1. `control-plane-spi` contiene solo i punti di aggancio e i tipi di dati che
   essi scambiano, compresi quelli condivisi con i servizi.
2. Nuova `control-plane-api` con i servizi del core.
3. Nuova `runtime-config-api` con il contratto di estensione di `runtime-config`.
4. Le tre librerie contengono solo interfacce, record, enum ed eccezioni.
5. Ogni modulo dichiara solo le librerie che usa: un provider che implementa
   soltanto punti di aggancio dipende solo da `control-plane-spi`.
6. Una regola ArchUnit rende verificabili i punti 4 e 5 e la direzione delle
   dipendenze.

## Non obiettivi

- Librerie `X-api` per gli altri moduli e la facciata Rust: progetti successivi.
- Cambiare il comportamento a runtime, le configurazioni o le API HTTP.
- Spostare tipi in `common`: la espongono gli SDK Java (`api project(':common')`)
  e la CLI, quindi diventerebbero tipi pubblici per chi scrive funzioni.

## Anti-obiettivi

- Qualsiasi cambiamento agli artefatti di produzione degli SDK. `sdks/java` usa
  `control-plane-spi` solo come dipendenza di test (`InvokeControllerTest`):
  possono cambiare solo i suoi import di test.
- Una dipendenza `control-plane-spi → control-plane-api`. È ammessa solo la
  direzione opposta.
- Eccezioni ArchUnit nuove o permanenti per far passare il refactoring.

## Approcci considerati

1. **Nuove librerie, stessi package.** Diff minimo, import invariati; il nome
   del package non dice in quale libreria sta un tipo. Scartato.
2. **Nuove librerie, package rinominati.** Scelto. Ogni package appartiene a
   una sola libreria; cambiano gli import di core, moduli e test.
3. **A tappe.** PR più piccole, ma serve un’eccezione temporanea alla regola
   «solo contratti» per le `NoOp*`. Scartato.

Per i tipi condivisi dalle due direzioni (`FunctionGeneration`,
`InvocationTask`, `OffloadTrigger`) sono state considerate: `common` (scartata,
vedi Non obiettivi); `control-plane-api` con `-spi → -api` (scartata: i
provider vedrebbero i servizi); una nuova `control-plane-model` (una libreria
in più). Scelta: **restano in `control-plane-spi`** e `control-plane-api`
dipende da `control-plane-spi` con `api project(...)`. I provider vedono solo
punti di aggancio e dati; i moduli che usano i servizi vedono anche i punti di
aggancio, ma sono quasi sempre gli stessi che li implementano.

## Decisioni

### Librerie e package

Il nome del package segue la convenzione già usata da `forecasting-api`
(`forecastingapi`) e `p2p-api` (`p2papi`).

| Libreria | Percorso | Package radice | Dipende da |
| --- | --- | --- | --- |
| `control-plane-spi` | `platform/libs/control-plane-spi` | `it.unimib.datai.nanofaas.controlplanespi.<area>` | `common` |
| `control-plane-api` | `platform/libs/control-plane-api` (nuova) | `it.unimib.datai.nanofaas.controlplaneapi.<area>` | `control-plane-spi` (`api`) |
| `runtime-config-api` | `platform/libs/runtime-config-api` (nuova) | `it.unimib.datai.nanofaas.runtimeconfigapi` | `control-plane-spi` solo se un tipo lo richiede |

Non si usa `controlplane.api`: è già il package del livello HTTP del core.
Le aree restano quelle di oggi (`capacity`, `deployment`, `offload`,
`registry`, `scheduler`, `service`, `sync`), tranne `config` e `queue`,
assorbite come indicato sotto.

### Classificazione dei 63 tipi

Regole: un’interfaccia implementata dai moduli e chiamata dal core va in
`-spi`; implementata dal core e chiamata dai moduli va in `-api`. Un tipo di
dati, un’eccezione o un’interfaccia-valore segue l’interfaccia che lo usa; se
lo usa anche un tipo di `-spi`, va in `-spi`. La tabella applica le regole ed è
stata verificata: nessun tipo di `-spi` si riferisce a un tipo di `-api`.

| Destinazione | Area | Tipi |
| --- | --- | --- |
| `control-plane-spi` | `deployment` | `ManagedDeploymentProvider`, `ImageInventorySource`, `ImageInventory`, `ManagedTargetResolution`, `ManagedInvocationTarget`, `ProvisionResult`, `ReplicaAdmissionToken`, `ReplicaStatus`, `PartialDeprovisionException` |
| | `registry` | `ImageValidator`, `ImageValidationException`, `FunctionRegistrationListener` |
| | `scheduler` | `SchedulingStrategy`, `SchedulingIndex`, `SchedulingTicket`, `TicketId`, `InvocationTask`, `InvocationKind` |
| | `capacity` | `FunctionGeneration`, `DispatchOwnership`, `QueuedInputLease`, `QueueFullException`, `InvocationQuotaExceededException` |
| | `sync` | `SyncQueueConfigSource`, `SyncQueueRuntimeDefaults` |
| | `offload` | `OffloadGateway`, `OffloadContext`, `OffloadTrigger`, `PlannedInvocationRoute`, `PlannedRemoteResult`, `OffloadFailedException`, `PlannedRouteRejectedException` |
| `control-plane-api` | `capacity` | `AdmissionLimitsControl`, `CapacityView`, `DispatchCapacity` |
| | `deployment` | `DeploymentWakeUpControl`, `ManagedDeploymentTarget`, `ReplicaObservation` |
| | `registry` | `FunctionCatalogView`, `ManagedReplicaControl`, `RegisteredFunction`, `ReplicaControlLease`, `ReplicaQuiesceToken`, `DeploymentMetadata`, `ReplicaOwnershipException` |
| | `scheduler` | `InvocationDispatch`, `QueueLifecycle`, `SchedulerControl`, `SchedulerSelection`, `SchedulerExecutors` (nuovo, vedi sotto) |
| | `service` | `InvocationEnqueuer`, `InvocationObservations`, `RetryScheduler` |
| | `sync` | `SyncQueueGateway`, `SyncQueueRejectReason`, `SyncQueueRejectedException` |
| | `offload` | `OffloadMeters` |
| `runtime-config-api` | — | `RuntimeConfigExtension`, `PreparedRuntimeConfigExtension`, `PreparedRuntimeConfigChange` |
| core (`platform/control-plane`) | invariato | `NoOpOffloadGateway`, `NoOpInvocationEnqueuer`, `NoOpSyncQueueGateway`, implementazione di `QueuedInputLease`, implementazione di `SchedulerExecutors` |

`DispatchOwnership` e `QueuedInputLease` sono interfacce di servizio, ma
restano in `-spi` perché `InvocationTask`, condiviso, le contiene.

### Implementazioni che escono dalle librerie

- `NoOpOffloadGateway`, `NoOpInvocationEnqueuer`, `NoOpSyncQueueGateway` e i
  metodi statici `noOp()` (per esempio `OffloadGateway.noOp()`,
  `InvocationEnqueuer.noOp()`) vanno nel core, che li usa quando il modulo manca.
- `QueuedInputLease` diventa un’interfaccia `extends AutoCloseable`;
  l’implementazione attuale (rilascio una sola volta) va nel core.
- `SchedulerLifecycleSupport` (creazione e chiusura di executor limitati, usato
  da core e `concurrency-control`) diventa il servizio `SchedulerExecutors` in
  `control-plane-api`, implementato dal core e pubblicato come bean.

### Regola ArchUnit

Una regola nuova, insieme alle regole sui moduli esistenti, verifica:

1. le classi di produzione di `controlplanespi..`, `controlplaneapi..` e
   `runtimeconfigapi..` sono interfacce, record, enum o eccezioni senza
   stato, e le interfacce non hanno metodi statici che restituiscono
   un’implementazione;
2. nessuna classe di `controlplanespi..` dipende da `controlplaneapi..`;
3. ogni libreria di contratto dipende solo da `common` e dalle librerie di
   contratto previste dalla tabella.

La coerenza tra dipendenze Gradle e requisiti dei descrittori è verificata dal
test di build descritto in «Dipendenze dei moduli».

Le regole esistenti che distinguono core e libreria di contratto per
sorgente, perché oggi condividono i package, si semplificano: il package basta.

### Tipi che oggi nessun modulo usa

Alcuni servizi e alcune eccezioni sono usati oggi solo dal core
(`InvocationDispatch`, `RetryScheduler`, `QueueLifecycle`, `CapacityView`,
`QueueFullException`, `InvocationQuotaExceededException`,
`PlannedRouteRejectedException`, `ReplicaOwnershipException`,
`SyncQueueRejectedException`). Restano comunque nella libreria indicata dalla
tabella: lo scopo è offrire il contratto ai consumatori futuri, non solo a
quelli attuali.

### Eccezione ArchUnit esistente

`ModuleBoundaryArchitectureTest` approva già una coppia: la configurazione di
`sync-queue` costruisce `EngineSyncQueueGateway` del core. L’eccezione resta
com’è, aggiornata ai nuovi nomi; risolverla è fuori ambito.

### Dipendenze dei moduli

Ogni `build.gradle` dichiara `control-plane-spi`, `control-plane-api`,
`runtime-config-api` secondo i tipi che il modulo usa. Ci si aspetta che i tre
provider dichiarino solo `control-plane-spi`; il builder lo verifica sul
codice.

Un modulo che usa il contratto di un altro modulo ne dichiara il requisito:
`requires.strong` se senza quel modulo non funziona, `requires.weak` se ne fa a
meno. Per `runtime-config-api` i contributori sono `forecasting`, che dichiara
già `requires.weak=runtime-config`, e `sync-queue`, che oggi non dichiara nulla
e riceve `requires.weak=runtime-config`. Entrambi funzionano senza
`runtime-config`: i loro parametri non diventano modificabili a caldo.

Un test di build verifica la coerenza tra `build.gradle` e descrittori: se un
modulo dipende da `X-api` di un altro modulo, il suo `module.properties` deve
dichiarare `X` in `requires.strong` o `requires.weak`.

## Vincoli

- Selezione dei moduli invariata: descrittori `module.properties`, default,
  `-PcontrolPlaneModules` e ricette continuano a funzionare come oggi.
- I nomi completi delle classi compaiono anche fuori dal codice Java:
  `config/proguard/reviewed-usage.pro`, `config/spotbugs/baseline.xml` ed
  `exclude.xml`, i file `META-INF/spring/*.imports` del core, i metadati
  `reachability-metadata.json` di `p2p-discovery`, `execution-runtime/build.gradle`
  e stringhe nei test (`ModuleBoundaryArchitectureTest`, `CoreArchitectureTest`,
  `CatalogPackageBoundaryTest`, `RuntimeArchitectureTest`,
  `SchedulerCompositionTest`, `ArchitectureTest` di `concurrency-control`).
  Vanno aggiornati tutti.
- Build nativa: i metadati di reachability e i runtime hints devono puntare ai
  nuovi nomi; una build nativa locale con la selezione di default deve passare.
- Il porting Rust usa la baseline Java `283e01a`; gli oracoli in
  `tools/java-oracles` e i riferimenti nei documenti Rust restano validi finché
  la baseline non viene spostata.

## Verifica attesa

- `./gradlew build` con selezione di default e con `-PcontrolPlaneModules=all`.
- Le combinazioni di moduli della CI (`gitops.yml`).
- `ModuleBoundaryArchitectureTest`, `CoreArchitectureTest`, le architetture
  dei moduli e la nuova regola, comprese fixture che la violano.
- Avvio del jar di default e del jar con `all`, come prova del cablaggio dei bean.
- Build nativa di default.

## Lasciato al builder

- L’ordine dei passi e la suddivisione in commit, purché ogni commit compili.
- La forma esatta di `SchedulerExecutors`, purché copra i due usi attuali.
- L’aggiornamento della documentazione (`docs/control-plane.md`, README dei
  moduli) ai nuovi nomi.
