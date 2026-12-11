# Divisione dei contratti del control plane Java

## Scopo

La piattaforma deve restare manutenibile mentre crescono i moduli. Ogni
componente pubblica il proprio contratto in una libreria dedicata, collocata
accanto alla sua implementazione: un consumatore trova il punto d’accesso dove
vive il proprietario e le dipendenze sono visibili nel `build.gradle`. Le
librerie di contratto contengono solo contratti: nessuna implementazione di
funzionalità.

Oggi `control-plane-spi` raccoglie in un solo artefatto contratti di
proprietari diversi:

- del core: catalogo, controllo delle repliche, osservazioni, capacità,
  accodamento e la callback `FunctionRegistrationListener`;
- del motore di esecuzione: strategie di scheduling, indice, ticket e tipi di
  lavoro condivisi (`InvocationTask`, `FunctionGeneration`);
- dei backend di deployment: `ManagedDeploymentProvider`, repliche, inventario
  e validazione delle immagini;
- dei moduli `offload`, `sync-queue` e `runtime-config`.

Contiene inoltre alcune implementazioni (`NoOp*`, `QueuedInputLease`,
`SchedulerLifecycleSupport`) e condivide con il core la radice di package
`it.unimib.datai.nanofaas.controlplane`, così che le regole architetturali
devono distinguere core e contratto per origine della classe.

## Convenzione generale

- **Il proprietario definisce l’API.** Un’API appartiene al componente che ne
  possiede la semantica e contiene sia le operazioni offerte ai consumatori
  sia le interfacce che un’estensione implementa. Per esempio, il motore
  definisce `SchedulingStrategy`, che le code implementano, e forecasting
  definisce `HoltForecastAlgorithm`, che `forecasting-wasm` implementa. La
  direzione della chiamata a runtime può essere opposta alla dipendenza di
  compilazione. Non esiste una separazione permanente tra `-spi` e `-api`:
  il core pubblica i propri servizi e punti di estensione in
  `control-plane-api`, che succede a `control-plane-spi`.
- **Un’API per proprietario.** Ogni modulo selezionabile ha la propria API;
  i tre backend di deployment condividono `deployment-provider-api`; il motore
  obbligatorio ha `execution-runtime-api`; il core ha `control-plane-api`.
- **Contenuto.** Interfacce e tipi di dati (record, enum, eccezioni), con al
  più controlli di validità nei costruttori e metodi di default che
  conservano la semantica attuale. Il proprietario implementa;
  l’implementazione arriva a runtime come bean.
- **Uso facoltativo dal core.** Il core può compilare contro l’API di un
  modulo, ma riceve il bean solo in modo facoltativo (`ObjectProvider` o
  `@Nullable`) e ha un fallback definito quando il modulo manca: la
  composizione `none` deve funzionare. Il contratto può quindi viaggiare nel
  JAR senza attivare il modulo che lo possiede.
- **Requisiti espliciti.** Un modulo che usa la funzionalità di un altro
  modulo tramite la sua API dichiara `requires.strong` o `requires.weak`. Le
  API del core, del motore e della famiglia di deployment sono contratti di
  piattaforma: usarle non seleziona alcun modulo.
- **Sola lettura per i moduli che nessuno chiama.** Il contratto espone ciò
  che il modulo già calcola; nessun comando nuovo.
- In Rust ogni modulo avrà una facciata `X::api` (`pub use` di tipi e
  funzioni, trait solo dove le implementazioni sono più d’una), imposta dal
  checker architetturale. È un progetto separato.

## Tipi di progetto

Tre ruoli distinti convivono sotto `platform/` e non vanno confusi.

| Ruolo | Riconoscimento | Inclusione | Selezione |
| --- | --- | --- | --- |
| **Modulo selezionabile** | `module.properties` alla radice, accanto al build file | Il plugin `io.github.nanofaas.build` lo scopre a qualunque profondità sotto `platform/modules` e lo include come `:control-plane-modules:<id>` con il `projectDir` reale | Per ID del descrittore, mai per nome di directory |
| **Progetto strutturale** | Build file senza descrittore (`execution-runtime`, `container-runtime`, `common`, `logging-runtime`) | `settings.gradle`, con il proprio nome Gradle | Mai: il motore è sempre presente, anche con `none` |
| **API** | Directory `api/` del proprietario, con build file proprio | `settings.gradle`, con il nome dell’artefatto | Mai: un contratto nel classpath non attiva il modulo |

Il plugin scende nelle directory contenitrici prive di build file (come
`deployment-provider/`), si ferma alla radice di ogni progetto e non esplora
`api/`, `src/`, `build/`, directory nascoste e link simbolici. L’ID del
descrittore non deve coincidere con il nome della directory: il backend
Kubernetes vive in `deployment-provider/k8s/` e resta
`k8s-deployment-provider`.

## Obiettivi

1. Tredici artefatti di contratto, uno per proprietario: 11 per i moduli
   selezionabili, `execution-runtime-api` per il motore e `control-plane-api`
   per il core.
2. `control-plane-spi` scompare: i suoi tipi passano ai rispettivi
   proprietari e il resto diventa `control-plane-api`.
3. Le librerie contengono solo interfacce, record, enum ed eccezioni; i
   fallback e le implementazioni passano ai consumatori o ai proprietari.
4. Ogni modulo dichiara solo le librerie che usa: un backend di deployment
   compila contro `deployment-provider-api` senza trascinare
   `control-plane-api`.
5. Layout fisico per proprietario: ogni API vive nella directory del
   componente che la definisce e `platform/libs/` scompare.
6. Regole ArchUnit e test di build rendono verificabili forma, dipendenze,
   proprietà e requisiti.

## Non obiettivi

- Cambiare il comportamento a runtime, le configurazioni, le API HTTP, i
  payload, le metriche o la selezione dei moduli.
- Nuove operazioni di comando sui moduli: le prime API espongono ciò che
  esiste già.
- Spostare tipi in `common`: la espongono gli SDK Java (`api project(':common')`)
  e la CLI, quindi diventerebbero tipi pubblici per chi scrive funzioni.
- La facciata Rust.

## Anti-obiettivi

- Qualsiasi cambiamento agli artefatti di produzione degli SDK. `sdks/java`
  usa i contratti solo come dipendenze di test: possono cambiare solo i suoi
  import di test.
- Una dipendenza di un’API verso `:control-plane` o verso l’implementazione
  di un modulo, e qualsiasi ciclo nel grafo Gradle.
- Eccezioni ArchUnit nuove o permanenti per far passare il refactoring.
- Duplicare un tipo in due API o introdurre alias per conservare un nome.

## Approcci considerati

1. **Nuove librerie, stessi package.** Diff minimo, import invariati; il nome
   del package non dice in quale libreria sta un tipo. Scartato.
2. **Separazione per direzione di chiamata.** `control-plane-spi` per i punti
   di aggancio, `control-plane-api` per i servizi del core, le altre API
   rinviate. Era la prima versione di questa specifica. Scartato dopo la
   revisione: lo stesso contratto finisce spezzato in due artefatti, i tipi
   condivisi dalle due direzioni (`FunctionGeneration`, `InvocationTask`,
   `OffloadTrigger`) vanno collocati d’ufficio nella `-spi`, e i contratti di
   motore, backend e moduli restano in un artefatto del core.
3. **API per proprietario, package rinominati.** Scelto. Ogni package
   appartiene a una sola libreria e ogni libreria a un solo proprietario. I
   tipi condivisi trovano posto nell’API di chi ne possiede la semantica e le
   dipendenze tra API seguono le firme. Cambiano gli import di core, moduli e
   test.

## Decisioni

### Mappa delle API

| Proprietario | Artefatto | Percorso | Prima superficie pubblica |
| --- | --- | --- | --- |
| Core | `control-plane-api` | `platform/control-plane/api/` | Catalogo, repliche, carico, controllo della capacità, accodamento, retry, `SchedulerExecutors`, callback `FunctionRegistrationListener`. Succede a `control-plane-spi`. |
| `execution-runtime` (obbligatorio) | `execution-runtime-api` | `platform/modules/execution-runtime/api/` | Strategie di scheduling, indice, ticket, selezione e tipi di lavoro condivisi. Il motore mantiene gli store e sincronizza gli accessi. |
| `k8s-deployment-provider`, `container-deployment-provider`, `containerd-deployment-provider` | `deployment-provider-api` | `platform/modules/deployment-provider/api/` | Un solo `ManagedDeploymentProvider`, con target, prenotazioni, repliche, inventario immagini, validazione immagini e relativi errori. |
| `async-queue` | `async-queue-api` | `platform/modules/async-queue/api/` | Riservato. La strategia per funzione implementa già il contratto del motore. |
| `sync-queue` | `sync-queue-api` | `platform/modules/sync-queue/api/` | Gateway di ammissione sincrona, cause di rifiuto, snapshot di configurazione. |
| `offload` | `offload-api` | `platform/modules/offload/api/` | Gateway, contesto, rotte, risultati, errori e callback per contabilizzare i tentativi. |
| `runtime-config` | `runtime-config-api` | `platform/modules/runtime-config/api/` | Estensioni per namespace, preparazione e commit delle modifiche. |
| `forecasting` | `forecasting-api` (esistente) | `platform/modules/forecasting/api/` | Sorgenti e risultati delle previsioni, arrivi esterni, estensione per algoritmi Holt. |
| `forecasting-wasm` | `forecasting-wasm-api` | `platform/modules/forecasting-wasm/api/` | Riservato. `WasmHoltForecastAlgorithm` continua a implementare `forecasting-api`. |
| `p2p-discovery` | `p2p-api` (esistente) | `platform/modules/p2p-discovery/api/` | Trasporto, endpoint, ricezione e sottoscrizioni dei peer. |
| `autoscaler` | `autoscaler-api` | `platform/modules/autoscaler/api/` | Ultima decisione di scaling per funzione (`ScalingDecision`). |
| `concurrency-control` | `concurrency-control-api` | `platform/modules/concurrency-control/api/` | Target per replica deciso dal governor, in sola lettura. Il limite applicato è già leggibile dal core. |
| `build-metadata` | `build-metadata-api` | `platform/modules/build-metadata/api/` | Il record `BuildMetadata` già restituito dal controller, tramite `BuildMetadataSource`. |

`async-queue-api` e `forecasting-wasm-api` nascono senza classi pubbliche: il
progetto e il nome riservano il posto del contratto, che entrerà quando il
modulo avrà un’operazione propria da esporre. Nessun alias o tipo fittizio.

### Layout fisico

```text
platform/control-plane/                   # :control-plane, wiring Spring e HTTP in src/
  api/                                    # :control-plane-api
platform/modules/
  execution-runtime/                      # :execution-runtime, strutturale, sempre composto
    api/                                  # :execution-runtime-api
  deployment-provider/                    # contenitore della famiglia, solo README
    api/                                  # :deployment-provider-api
    container-runtime/                    # :container-deployment-runtime, strutturale
    k8s/                                  # id=k8s-deployment-provider
    container/                            # id=container-deployment-provider
    containerd/                           # id=containerd-deployment-provider
  sync-queue/                             # :control-plane-modules:sync-queue
    api/                                  # :sync-queue-api
    src/
    build.gradle
    module.properties
    openapi.yaml
    README.md
  <altro-modulo>/api/                     # stesso schema; P2P mantiene :p2p-api
shared/java/
  common/                                 # :common
  logging-runtime/                        # :logging-runtime
```

Il percorso logico di un modulo è sempre `:control-plane-modules:<id>`, anche
quando la directory ha un nome abbreviato; i frammenti OpenAPI restano nella
directory del modulo. Lo spostamento delle directory precede ogni cambio di
package e non modifica nomi Gradle, ID o selezioni. Durante la migrazione
`:control-plane-spi` occupa già `platform/control-plane/api/` e
`:workload-metrics` resta in `platform/libs/` finché i suoi tipi non passano
ai proprietari; al termine `platform/libs/` non esiste più.

### Package

La radice segue la convenzione di `forecasting-api` (`forecastingapi`) e
`p2p-api` (`p2papi`): `it.unimib.datai.nanofaas.<artefatto senza trattini>`,
per esempio `executionruntimeapi`, `deploymentproviderapi`, `syncqueueapi`.
`control-plane-api` usa `it.unimib.datai.nanofaas.controlplaneapi.<area>`,
con le aree di oggi (`capacity`, `deployment`, `registry`, `scheduler`,
`service`); `queue` confluisce in `capacity`. Non si usa `controlplane.api`:
è già il package del livello HTTP del core. `forecasting-api` e `p2p-api`
conservano nomi e package. I nomi semplici e le firme dei tipi spostati si
conservano, salvo le factory e le implementazioni indicate sotto.

### Classificazione dei tipi

Regola: un tipo va nell’API del proprietario della sua semantica. Un tipo di
dati, un’eccezione o un’interfaccia-valore segue l’interfaccia che lo usa;
se lo usano API diverse, va in quella da cui le altre possono dipendere
secondo il grafo sotto.

| Destinazione | Tipi |
| --- | --- |
| `execution-runtime-api` | `SchedulingStrategy`, `SchedulingIndex`, `SchedulingTicket`, `TicketId`, `SchedulerControl`, `SchedulerSelection`, `InvocationTask`, `InvocationKind`, `FunctionGeneration`, `DispatchOwnership`, `QueuedInputLease` |
| `deployment-provider-api` | `ManagedDeploymentProvider`, `ManagedInvocationTarget`, `ManagedTargetResolution`, `ReplicaAdmissionToken`, `ReplicaStatus`, `ProvisionResult`, `PartialDeprovisionException`, `ImageInventorySource`, `ImageInventory`, `ImageValidator`, `ImageValidationException` |
| `control-plane-api` | `capacity`: `AdmissionLimitsControl`, `CapacityView`, `DispatchCapacity`, `InvocationQuotaExceededException`, `QueueFullException`, `WorkloadMetricsSource`, `WorkloadCapacityController`; `deployment`: `ManagedDeploymentTarget`, `DeploymentWakeUpControl`, `ReplicaObservation`; `registry`: `FunctionCatalogView`, `FunctionRegistrationListener`, `RegisteredFunction`, `ManagedReplicaControl`, `ReplicaControlLease`, `ReplicaQuiesceToken`, `DeploymentMetadata`, `ReplicaOwnershipException`; `scheduler`: `InvocationDispatch`, `QueueLifecycle`, `SchedulerExecutors` (nuovo); `service`: `InvocationEnqueuer`, `InvocationObservations`, `RetryScheduler` |
| `offload-api` | `OffloadGateway`, `OffloadContext`, `OffloadTrigger`, `PlannedInvocationRoute`, `PlannedRemoteResult`, `OffloadFailedException`, `PlannedRouteRejectedException`, `OffloadMeters` |
| `sync-queue-api` | `SyncQueueGateway`, `SyncQueueRejectReason`, `SyncQueueRejectedException`, `SyncQueueConfigSource`, `SyncQueueRuntimeDefaults` |
| `runtime-config-api` | `RuntimeConfigExtension`, `PreparedRuntimeConfigExtension`, `PreparedRuntimeConfigChange` |
| `build-metadata-api` | `BuildMetadata` con i record annidati, `BuildMetadataSource` (nuovo) |
| `autoscaler-api` | `ScalingDecision`, `ScalingDecisions` (nuovo) |
| `concurrency-control-api` | `ConcurrencyTargets` (nuovo) |
| core (`platform/control-plane`) | Fallback `NoOp*` e degli altri contratti facoltativi, `BoundedSchedulerExecutors`, `WorkloadMetricsBinder`, `WorkloadMetricNames`, parsing HTTP di `OffloadContext` |

`OffloadMeters` segue `OffloadTrigger` in `offload-api`, anche se la callback
è implementata dal core. `:workload-metrics` scompare: i due contratti vanno
nel core, binder e nomi delle metriche nella sua implementazione.

### Implementazioni che escono dalle librerie

- I fallback di `OffloadGateway`, `InvocationEnqueuer`, `SyncQueueGateway`,
  `ImageValidator`, `DeploymentWakeUpControl`, `SyncQueueConfigSource` e
  `RetryScheduler`, comprese le factory statiche come `OffloadGateway.noOp()`,
  vanno nel core, che li usa quando il modulo manca. Singleton, precedenza dei
  bean e valori restano quelli di oggi. Lo stesso vale per
  `ExternalArrivalObserver.noOp()` di `forecasting-api`, che passa ai
  chiamanti reali in core e forecasting.
- `QueuedInputLease` diventa un’interfaccia con `void close()`;
  l’implementazione che rilascia una sola volta va nel motore.
- `SchedulerLifecycleSupport` (creazione e chiusura di executor limitati, usato
  da core e `concurrency-control`) diventa il servizio `SchedulerExecutors` in
  `control-plane-api`; il core pubblica `BoundedSchedulerExecutors` come bean
  di default, anche con `none`.
- `OffloadContext.fromHttp(...)` passa accanto a `InvocationController`.
- `BuildMetadataProvider` diventa il bean che implementa `BuildMetadataSource`.

### Dipendenze tra gli artefatti

Archi pubblici ammessi, giustificati dalle firme:

- `offload-api → execution-runtime-api` e `sync-queue-api →
  execution-runtime-api`, per `InvocationTask`;
- `control-plane-api → execution-runtime-api`, per i tipi condivisi di
  generazione e capacità;
- `control-plane-api → deployment-provider-api`, per le firme che espongono
  `ReplicaStatus` o `ProvisionResult`;
- ogni API può dipendere da `common`.

`execution-runtime-api` resta indipendente dal core e dalle API facoltative.
Nessuna API raggiunge `:control-plane` o l’implementazione di un modulo. I
backend compilano contro `deployment-provider-api` senza
`control-plane-api`. Il core concreto compone il motore e i servizi
facoltativi; i consumatori dei contratti compilano contro
`control-plane-api`, non contro il progetto eseguibile. Il grafo Gradle
resta aciclico.

### Requisiti dei moduli

Un modulo che usa la funzionalità di un altro tramite la sua API ne dichiara
il requisito: `requires.strong` se senza quel modulo non funziona,
`requires.weak` se ne fa a meno. Si allineano `sync-queue → runtime-config`
(debole) e `offload → forecasting, p2p-discovery` (deboli). Restano
`forecasting → runtime-config` debole, `forecasting-wasm → forecasting` forte
e i `requires.oneOf` delle code. Leggere un inventario facoltativo o un
`ReplicaStatus` non seleziona Kubernetes né un altro backend. Le dipendenze
dal proprio contratto non introducono autorequisiti.

### Regole verificabili

Un test ArchUnit aggregato, in un progetto che non è dipendenza di produzione
delle API (per esempio `:control-plane`), controlla ciascun artefatto
delimitandolo tramite il suo output Gradle o il code source di un suo tipo:

1. le classi di produzione sono interfacce, record, enum o eccezioni senza
   stato, e le interfacce ordinarie non hanno metodi statici che
   restituiscono un’implementazione (le factory della sealed
   `ReplicaObservation` restano ammesse);
2. ogni API dipende solo da `common` e dalle API previste dal grafo;
3. le API riservate passano il controllo senza marker sintetici.

`tools/build-tests` verifica la mappa contro i descrittori effettivi e i
progetti inclusi: ogni modulo possiede esattamente un’API, solo la famiglia
deployment condivide la destinazione, il `projectDir` delle 13 API è quello
della mappa, e ogni uso di un’API di modulo nelle configurazioni di
produzione (`api`, `implementation`, `compileOnly`) è coperto da un
requisito del descrittore. Le dipendenze di test restano libere.

Le regole esistenti che distinguono core e contratto per origine, perché oggi
condividono i package, si semplificano dove il package basta; restano dove
core e motore condividono ancora package.

### Eccezione ArchUnit esistente

`ModuleBoundaryArchitectureTest` approva oggi una coppia: la configurazione di
`sync-queue` costruisce `EngineSyncQueueGateway` del core. Con
`sync-queue-api` la composizione di questi oggetti passa al core, il modulo
scambia solo configurazione e callback tramite la propria API e l’eccezione
viene rimossa.

### Tipi che oggi nessun modulo usa

Alcuni servizi ed eccezioni sono usati oggi solo dal core
(`InvocationDispatch`, `RetryScheduler`, `QueueLifecycle`, `CapacityView`,
`QueueFullException`, `InvocationQuotaExceededException`,
`PlannedRouteRejectedException`, `ReplicaOwnershipException`,
`SyncQueueRejectedException`). Restano comunque nell’API del proprietario: lo
scopo è offrire il contratto ai consumatori futuri, non solo a quelli attuali.

## Vincoli

- Selezione dei moduli invariata: descrittori `module.properties`, default,
  `-PcontrolPlaneModules`, ricette, gli stessi 13 ID e i percorsi logici
  `:control-plane-modules:<id>`.
- Il plugin `io.github.nanofaas.build` deve scoprire i descrittori nelle
  directory annidate prima che le directory si spostino; NanoFaaS ne adotta
  una versione pubblicata.
- I nomi completi delle classi compaiono anche fuori dal codice Java:
  `config/proguard/reviewed-usage.pro`, `config/spotbugs/baseline.xml` ed
  `exclude.xml`, i file `META-INF/spring/*.imports`, i runtime hints e i
  metadati `reachability-metadata.json`, i build file e le stringhe nei test
  architetturali e di composizione, i benchmark Java sotto `docs/experiments`.
  Vanno censiti prima di ogni spostamento e aggiornati tutti, compresi import
  wildcard e nomi binari annidati. I percorsi compaiono in `settings.gradle`,
  Dockerfile e contesti di build, script, CI e documentazione operativa; le
  citazioni storiche restano invariate.
- Build nativa: i metadati di reachability e i runtime hints devono puntare ai
  nuovi nomi; una build nativa locale con la selezione di default deve passare.
- Il porting Rust usa la baseline Java `283e01a`; gli oracoli in
  `tools/java-oracles` e i riferimenti nei documenti Rust restano validi finché
  la baseline non viene spostata.

## Verifica attesa

- `./gradlew projects` e `:control-plane:printSelectedControlPlaneModules`
  per `none`, default e `all` identici alla baseline del layout piatto, con
  lo stesso OpenAPI composto.
- `./gradlew build` con selezione di default e con `-PcontrolPlaneModules=all`;
  `releaseChecks` e `deadCodePublic`.
- Le combinazioni di moduli della CI (`gitops.yml`) e i test di ciascun
  backend selezionato singolarmente.
- Le regole architetturali, comprese fixture che le violano, e
  `./gradlew -p tools/build-tests test`.
- Avvio dei bootJar `none`, default e `all`, con health `UP`, come prova del
  cablaggio dei bean e dei fallback.
- Build nativa con `nativeControlPlaneModules` e prova P2P tra due nodi.

## Lasciato al builder

- La suddivisione in commit, purché ogni commit compili e i test del passo
  passino.
- La forma esatta dei nuovi servizi di sola lettura, purché esponga solo ciò
  che il modulo già calcola.
- L’aggiornamento della documentazione (`docs/control-plane.md`, README dei
  moduli) con la tabella di proprietà e la differenza tra contratto nel
  classpath e implementazione selezionata.
