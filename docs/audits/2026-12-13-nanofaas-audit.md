# NanoFaaS · revisione Java e Rust del 13 dicembre 2026

Ho confrontato [Java 970fc91f4](https://github.com/Nanofaas/nanofaas-control-plane-java/commit/970fc91f4ebfeecd7f12b2278dab83fbc270f772) e [Rust 22778ae](https://github.com/Nanofaas/nanofaas-control-plane-rust/commit/22778ae6b5ca0eae536067002e39626342da131a). I due worktree di prova hanno lo stesso albero Git dei rispettivi merge. Ho controllato anche il plugin Gradle 0.1.7 e i due punti di integrazione nel checkout locale NanoLab a 22650db1. I percorsi sotto sono relativi al progetto indicato.

I 35 controlli pre-merge hanno verificato le configurazioni coperte dalle due PR. Le prove aggiuntive seguenti riguardano il comportamento fuori da quelle configurazioni. Non ho pubblicato artefatti, modificato i repository o eseguito un deploy su un cluster. Le prove di avvio Rust usano i binari locali già verificati di b67ac283, con gli stessi sorgenti di produzione del merge.

## Priorità alta

### 1. La verifica Java accetta una suite scheduler parziale

**Riprodotto.** Entrambi i comandi seguenti hanno avuto successo con la stessa ricetta. Il primo ha prodotto un solo XML dello scheduler con 16 casi. Il secondo ne ha prodotti 12 con 161 casi, tutti superati.

```sh
./gradlew -Precipe=recipes/cli-admin.yaml :scheduler:test --tests '*PendingWorkStoreTest' verifyRecipeModules
./gradlew -Precipe=recipes/cli-admin.yaml :scheduler:test
```

[Il controllo Gradle](https://github.com/Nanofaas/nanofaas-control-plane-java/blob/970fc91f4ebfeecd7f12b2278dab83fbc270f772/gradle/module-contracts.gradle#L118-L137) richiede almeno un caso riuscito di una classe precisa. Questo impedisce di riusare i risultati di un'esecuzione precedente, ma consente di saltare anche architettura, conformità, modello e corse durante il cambio di strategia. [Il controllo XML aggiuntivo](https://github.com/Nanofaas/nanofaas-control-plane-java/blob/970fc91f4ebfeecd7f12b2278dab83fbc270f772/scripts/verify-java-selection.py#L100-L112) viene eseguito dallo script della matrice. L'assemblaggio ordinario non lo invoca.

**Correzione e prova di accettazione.** Consentire filtri durante lo sviluppo. Rifiutare i filtri di inclusione o esclusione che riducono le prove obbligatorie durante la verifica di una distribuzione. Controllare le suite base e, con entrambe le code, le tre suite condizionali. Aggiungere una regressione per il primo comando e una per una singola suite esclusa. Mantenere indipendente la CLI. Evitare soglie fisse di 161 test, che diventerebbero fragili ogni volta che la suite cambia.

### 2. Due percorsi Rust producono artefatti con garanzie diverse

**Riprodotto e verificato nel codice.** La [ricetta YAML di xtask](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/xtask/src/main.rs#L94-L124) chiama direttamente le build server e CLI. Il [percorso build](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/xtask/src/main.rs#L188-L194) esegue le verifiche solo in presenza di `--verify`. Il [plugin Gradle](https://github.com/Nanofaas/nanofaas-gradle-plugin/blob/v0.1.7/src/main/java/it/unimib/datai/nanofaas/gradle/RecipeRust.java#L92-L95) passa quel flag per il server Rust. La CI Rust usa prevalentemente [build --verify](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/.github/workflows/ci.yml#L96-L109). Ho provato ad aggiungere `--verify` a `recipe assemble` e ho ottenuto `unexpected recipe argument --verify`.

```sh
cargo run --locked -p xtask -- recipe assemble --recipe recipes/cli-admin.yaml --output target/check-admin --verify
```

Il manifest distingue moduli, revisione e digest, ma non attesta l'esecuzione dei test. Inoltre [la verifica del crate scheduler](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/xtask/src/verify.rs#L61-L74) guarda solo l'esito di Cargo, mentre [i tre target dei moduli](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/xtask/src/verify.rs#L220-L249) devono avere almeno un caso superato. È un rischio di copertura se una futura modifica disabilita i test del crate. Non ho rimosso test per simulare quel caso.

**Correzione e prova di accettazione.** Far passare le distribuzioni YAML e Gradle per una verifica comune sulla selezione risolta, con le sole suite pertinenti al prodotto richiesto. Lasciare un percorso rapido esplicito per lo sviluppo. Verificare che un test fallito di un modulo selezionato blocchi l'output, che un modulo escluso possa essere fisicamente assente e che la CLI isolata non debba costruire un server. Collegare i risultati alla revisione e alla composizione dell'artefatto.

### 3. L'assembly Rust con CLI può invalidare da solo il checkout

**Riprodotto in un clone pulito.** In un checkout temporaneo, con una directory di destinazione che Git non ignora, il comando seguente scrive il binario server e il manifest. Poi fallisce con `source tree is dirty`. Gli unici file non tracciati sono i due appena prodotti. Un secondo tentativo trova la directory occupata. Spostando il risultato parziale fuori dal clone e ripetendo in `target/review-cli-core` ho ottenuto entrambi i binari ed entrambi i manifest.

```sh
cargo run --locked -p xtask -- recipe assemble --recipe recipes/cli-core.yaml --output dist/cli-core
```

[Il server viene pubblicato prima di compilare la CLI](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/xtask/src/main.rs#L99-L112). [La seconda compilazione ricontrolla Git](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/xtask/src/lib.rs#L732-L737). La protezione dalla sovrascrittura è corretta e va mantenuta.

**Correzione e prova di accettazione.** Preparare le due componenti in un'area temporanea, verificare che corrispondano alla stessa revisione e rendere visibile l'intera directory solo a successo completato. Provare una destinazione nuova in `dist/`, una in `target/`, una esterna e un errore CLI dopo la build server. In caso di errore non deve rimanere una distribuzione parziale. Nel frattempo usare una destinazione nuova sotto `target/` o `artifacts/`.

### 4. Il chart Java non può avviare direttamente un control plane Rust

**Riprodotto con Helm e --dump-config.** Ho renderizzato [il Deployment](https://github.com/Nanofaas/nanofaas-control-plane-java/blob/970fc91f4ebfeecd7f12b2278dab83fbc270f772/deploy/helm/nanofaas/templates/control-plane-deployment.yaml#L37-L96) con i valori predefiniti e provato argomento e variabili letterali sui profili Rust core ed entrambe le code. Non ho creato un cluster. Il chart attuale è specifico per Java. La differenza blocca il riuso della stessa procedura di deploy cambiando soltanto l'immagine.

| Input | Esito |
|---|---|
| `-Dreactor.netty.ioWorkerCount=1` | Rust si ferma con `unsupported option`. |
| `NANOFAAS_P2P_SHAREFUNCTIONS=false` | La presenza stessa della variabile viene rifiutata se manca il modulo P2P. |
| `NANOFAAS_SCHEDULER_STRATEGY=""` | Il core senza code la rifiuta. Il profilo con entrambe le code la accetta. |
| `NANOFAAS_INVOCATION_CAPACITY_INGRESS_BODY_BYTES=64` | Java restituisce HTTP 413 su un payload di 153 byte. Rust rifiuta la variabile. Il nome compatto [riconosciuto da Rust](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/crates/control-plane/src/bootstrap/startup_input.rs#L178-L187), `NANOFAAS_INVOCATIONCAPACITY_INGRESSBODYBYTES`, funziona con entrambi. |
| Solo `SERVER_PORT` e `MANAGEMENT_SERVER_PORT` | Rust mantiene il bind su loopback. Occorrono indirizzi espliciti accessibili al Service. |

**Correzione e prova di accettazione.** Separare gli argomenti JVM e Rust nel chart. Generare le variabili opzionali in base alle capacità della distribuzione. Usare limiti espliciti e verificare sia i valori di default sia gli override. In CI eseguire il rendering e validare gli input effettivi con `--dump-config`, poi verificare readiness, liveness e raggiungibilità API da un secondo processo o pod. Per le immagini Rust il [plugin richiede Linux](https://github.com/Nanofaas/nanofaas-gradle-plugin/blob/v0.1.7/src/main/java/it/unimib/datai/nanofaas/gradle/RecipeTasks.java#L250-L256). Ho confermato il rifiuto su macOS già durante `validateRecipe` con `recipes/gradle/local-demo-rust.yaml`. Separare nel flusso di lavoro la validazione della ricetta dalla disponibilità del builder Linux.

## Priorità alta prima di confrontare le prestazioni

### 5. Gli eventi di coda hanno configurazioni e istanti iniziali diversi

**Confermato nel codice e nei log.** [Java](https://github.com/Nanofaas/nanofaas-control-plane-java/blob/970fc91f4ebfeecd7f12b2278dab83fbc270f772/platform/control-plane/src/main/resources/application.yml#L202) usa `it.unimib.datai.nanofaas.scheduler.QueueObservation`, disattivato per default. Il checkout NanoLab imposta ancora la categoria `it.unimib.datai.nanofaas.execution.QueueObservation` in `packages/nanolab/src/nanolab/plans/one_shot_common.py:336` e la cerca in `packages/nanolab/src/nanolab/tasks/one_shot/logging.py:610`. Aggiornare un solo punto lascerebbe incompleta la raccolta.

[Rust](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/crates/control-plane/src/modules/execution_runtime/queue.rs#L381-L435) usa la seconda categoria e il [livello globale INFO](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/crates/control-plane/src/core/config/config.rs#L868-L875). La registrazione include allocazione degli attributi e [scrittura sincrona su stdout](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/crates/control-plane/src/core/observability/log_event.rs#L69-L76). Nel log delle tre suite HTTP Rust ho contato 870 eventi. Non ho misurato l'impatto sulla latenza.

Anche abilitando lo stesso logging, il tempo calcolato ha due significati diversi.

- [Java](https://github.com/Nanofaas/nanofaas-control-plane-java/blob/970fc91f4ebfeecd7f12b2278dab83fbc270f772/platform/core/scheduler/src/main/java/it/unimib/datai/nanofaas/scheduler/SchedulerEngine.java#L394-L418) acquisisce il timestamp di inserimento dopo aver aggiornato store e indice, sotto il lock.
- [Rust](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/crates/control-plane/src/modules/execution_runtime/queue.rs#L588-L621) usa il timestamp di creazione del ticket, precedente alla [presa del lock e all'inserimento](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/platform/core/scheduler/src/engine.rs#L394-L434). Sotto contesa include tempo aggiuntivo.

**Correzione e prova di accettazione.** Definire un istante comune di ingresso e distinguere l'eventuale tempo prima dell'ammissione. Disaccoppiare in Rust la telemetria di coda dal livello globale. Adattare avvio e query NanoLab alla versione osservata, correlare gli eventi per processo, esecuzione e tentativo, ordinare per tempo monotono, rilevare duplicati e trattare le coppie mancanti come dati indisponibili. Aggiungere una prova con inserimento bloccato deliberatamente. Ricalibrare prima di confrontare le latenze.

**Rischio di test intermittente.** [Il test Java](https://github.com/Nanofaas/nanofaas-control-plane-java/blob/970fc91f4ebfeecd7f12b2278dab83fbc270f772/platform/modules/offload/src/test/java/it/unimib/datai/nanofaas/modules/offload/oneshot/routing/RouletteQueueE2eTest.java#L94-L104) assume che gli eventi arrivino all'appender nell'ordine QUEUED, DISPATCH. Il worker viene svegliato sotto il lock e la scrittura di QUEUED avviene dopo il rilascio. Il test potrebbe dipendere dalla pianificazione dei thread. Non ho osservato un fallimento. Controllare unicità e timestamp per tipo di evento senza dipendere dall'ordine di arrivo. La [documentazione](https://github.com/Nanofaas/nanofaas-control-plane-java/blob/970fc91f4ebfeecd7f12b2278dab83fbc270f772/docs/testing/one-shot-roulette.md#L33-L40) menziona anche RETURNED, che non ho trovato tra gli eventi emessi dai due scheduler.

## Differenze da preservare o rendere esplicite

| Ambito | Java | Rust | Indicazione |
|---|---|---|---|
| Moduli | 13 directory con test API, logica e CLI | 13 directory con `tests/api.rs`, `server.rs` e `cli.rs` | La presenza dei file garantisce la struttura. Per le funzionalità reali servono anche prove del comportamento. |
| API | 4 progetti con tipi propri, 7 che riesportano contratti e 2 senza tipi propri | `api/mod.rs` anche per le API intenzionalmente vuote | In entrambi async-queue e forecasting-wasm non aggiungono tipi pubblici. Non introdurre tipi artificiali solo per uniformare il conteggio. |
| Scheduler | `:scheduler` è parte del server anche senza code, tiene il motore separato da `:execution-runtime` in produzione | Il crate esiste nel workspace, dipende dal runtime ed entra nel server con una coda | Non imporre lo stesso grafo se l'assenza del motore nel core Rust è voluta. Documentare la differenza di dipendenze. |
| Test locali | `:scheduler:test` con entrambe le code esegue 161 casi | 21 test diretti. [Motore e worker](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/crates/control-plane/src/lib.rs#L743-L761) vengono testati nel control plane con entrambe le code. I test HTTP sono richiamati dall'host. | Dare agli sviluppatori un unico comando per profilo che indichi i target effettivamente eseguiti. |
| Composizione | La matrice controlla le suite condizionali e rimuove i sorgenti non selezionati | [In sviluppo](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/crates/control-plane/src/lib.rs#L726-L736) le strategie vengono incluse per percorso, nella ricetta si usano i crate. Alcune implementazioni, per esempio [Kubernetes](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/crates/control-plane/src/lib.rs#L701-L718), sono ancora incluse per percorso. | Verificare anche la composizione reale. Non inferire isolamento completo dalla sola presenza di un crate compilato. |
| Contratto CLI | La base corrente è 970fc91f4 | [Il confronto CI](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/.github/workflows/ci.yml#L120-L141) usa Java 848c84215, fissato anche nello [script](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/scripts/verify-cli-api.py#L16-L26). | Nessuna differenza riscontrata fra quelle revisioni nei frammenti OpenAPI, nelle ricette CLI e nello script Java. Tenere il riferimento riproducibile e aggiungere un controllo periodico contro main. |
| Immagini | Il chart è orientato a JVM e native. Il plugin produce la distribuzione mista | Lo [script locale](https://github.com/Nanofaas/nanofaas-control-plane-rust/blob/22778ae6b5ca0eae536067002e39626342da131a/scripts/package-control-plane-image.sh#L16-L19) produce un archivio e `package-report.json`. Il [percorso Gradle](https://github.com/Nanofaas/nanofaas-gradle-plugin/blob/v0.1.7/src/main/java/it/unimib/datai/nanofaas/gradle/RecipeRust.java#L109-L116) imposta anche indirizzi di ascolto predefiniti. | Dichiarare quale artefatto è pronto per il deploy. Provare il container con gli stessi argomenti, volumi e utente del deployment. |

## Sequenza di lavoro proposta

1. Riparare l'assembly Rust in due fasi e aggiungere la regressione su destinazioni ignorate e non ignorate.
2. Rendere esplicita la verifica di distribuzione nei due progetti. Mantenere veloci le build di sviluppo. Per le ricette selezionate provare anche filtri parziali, CLI isolata, fork esterno e dipendenze mancanti.
3. Allineare il contratto di telemetria e correggere NanoLab prima della prossima campagna di confronto.
4. Aggiungere un profilo Helm Rust e una prova Linux della ricetta mista Gradle con il plugin pubblicato. Verificare prima il rendering, poi la raggiungibilità del servizio e la persistenza del catalogo.
5. Conservare separatamente il controllo periodico tra i due main e le prove riproducibili su versioni fissate. Evitare di ripetere l'intera matrice per ogni commit intermedio.
