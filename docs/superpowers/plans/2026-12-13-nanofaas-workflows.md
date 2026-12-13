# NanoFaaS · piano di lavoro dopo l’estrazione dello scheduler

**Stato** — approvato il 13 dicembre 2026. Implementazione completata sui quattro rami. Le prove locali sono riepilogate sotto. Restano aperte le verifiche di ambiente.

**Obiettivo** — verificare che la distribuzione consegnata corrisponda ai moduli richiesti, sia avviabile e consenta un confronto attendibile tra Java e Rust.

**Base** — [Audit riproducibile](../../audits/2026-12-13-nanofaas-audit.md). I problemi di assembly parziale, filtro Java e configurazione Helm sono stati riprodotti. L’ordine di consegna degli eventi Java è coperto da una regressione. La parità funzionale dello scheduler già verificata resta la baseline.

## Verifiche locali del 13 dicembre

Le schede M1–M5 conservano il piano iniziale. Questa pagina registra le prove effettive. I commit nelle tabelle identificano i test eseguiti durante la migrazione. I digest si riferiscono ai relativi binari di sviluppo.

| Componente | Evidenza |
|---|---|
| Java `4f6bec976` | `./gradlew test --continue` e `./gradlew releaseChecks -PcontrolPlaneModules=all` superati. Con `scripts/verify-java-selection.py` sono passati core, async-only, sync-only, queues, k8s, container, containerd e fork. Dopo un reset TCP nella preparazione di un test sono passate due ripetizioni mirate e la selezione k8s completa. |
| Scheduler Java | Con entrambe le code e con k8s sono riusciti 161 casi in 12 suite per profilo. Con una coda sono riusciti 88 casi in 9 suite. Il JAR core di prova occupava 34.384.723 byte. Il test HTTP ha verificato enqueue con 501, successo al secondo tentativo e arresto dopo tre tentativi con due retry. Per il fork sono stati verificati i tre casi di dichiarazione assente, negativa e positiva. |
| Rust `3e51c7b` | `cargo fmt --all -- --check` e manifest separati. `cargo test --locked --workspace --no-fail-fast` con un thread per i test dopo una collisione su una porta temporanea. Sono riusciti 945 casi, 3 ignorati. `sh scripts/check_architecture.sh` ha coperto 2.117 combinazioni e 15 fixture. Inventario di 2.676 casi Java e controlli dei 13 moduli ufficiali. Rimosse tutte le 102 eccezioni transitorie. |
| Selezione Rust | `python3 scripts/test-recipe-isolation.py` con cinque profili. CLI a `d668acf` confrontata su 36 operazioni per ciascuna revisione Java `848c84215` e `3e7111428`. Verifiche separate per containerd su Linux con 36 test superati e un caso ignorato. |
| NanoLab `a7052236` | Su Linux, unione simulata con `90511e0c` e Java `4f6bec976`. Con `uv run --locked --package nanolab pytest --no-cov packages/nanolab/tests/one_shot` sono riusciti 1.983 test e 20 sottotest, 35 saltati. Ruff, basedpyright e sei controlli degli import superati. Avviati edge e cloud Rust su loopback con cataloghi temporanei e risposta simulata alla richiesta di versione Docker. |
| Plugin `145f5ff` e chart | `./gradlew test` con 98 test riusciti. Su macOS, 0.1.7 rifiuta la validazione della ricetta Rust. La build candidata la accetta e rifiuta l'assembly dell'immagine, anche in combinazione. Verifiche Helm e della distribuzione con binari Rust reali per core e code. 62 test riusciti. |

### Artefatti Rust verificati

Per `cli-core` è stato usato `xtask recipe assemble --recipe recipes/cli-core.yaml --output dist/cli-core`. Per gli altri profili è stato usato `xtask build --verify` con i moduli ufficiali indicati alla revisione della riga. I profili sono stati eseguiti su macOS arm64, salvo la riga Linux.

| Revisione | Selezione | SHA-256 |
|---|---|---|
| `7c50216` | cli-core, server | `6b350064163cbe602dfb95b265b4f73e0ca3cce2eb9018b1f9a13ece3d1b17a8` |
| `7c50216` | cli-core, CLI | `ae7bd5208d50d9a94d333c0dc402a1c640ab93698057189fcfa4335d2ed77871` |
| `c691b42` | p2p-discovery | `a87f788e1ae4d3ded255c6e9b3822f4a6df23164a522bc3bb38e2ad4686b3af4` |
| `c691b42` | container-deployment-provider | `c3696774361730a9d346706314df6793d325916f8978944584b8d615ae518391` |
| `0844f29` | async-queue, runtime-config, sync-queue | `bee07423d6f4eb53620cd984161e40411ba77cee74eeb02b0dc710af058def4e` |
| `0844f29` | async-queue, autoscaler, build-metadata, concurrency-control, forecasting, forecasting-wasm, runtime-config, sync-queue | `14f7038bbcf805dc86e4223912dd6df0f4668e848de6bdee0ffef0a5ff60600b` |
| `1d66e4e` | offload | `3a928d6e95079543d0e79dc14ddeecca7c3f3f50c8605da82ba6a41c490f8b4f` |
| `1d66e4e` | offload, p2p-discovery | `360bb1a4098259e9deb6a8a5b57c9183cbbe723945b3b549c4c1cfd24336780d` |
| `9233aae` | container-deployment-provider, forecasting, offload, p2p-discovery, sync-queue | `632366ebad99f4de691d7ca3530ea0b99ded056a2e6695c2058640fc46c3e308` |
| `9233aae` | core | `4b1cf46eb699755e2380a50ed4a047e0c83681b566ee3915c74da24d16e980ba` |
| `9233aae` | async-queue | `8ee9e36a24223a09fe47a8a26c92578ccff45053e7c105416744dd76e3af0399` |
| `9233aae` | runtime-config | `ef49f79f2797f318e73cc3fc88e75c95576c6d7e68447fe454b4ceca593d3262` |
| `9233aae` | sync-queue | `8a268759a0566ea4cd68729a87b1c922817c9eeded4b943ab0f698b91791db7f` |
| `67a9c15` | Linux, async-queue, concurrency-control, forecasting, k8s-deployment-provider, runtime-config, sync-queue | `5e634d6922ee57590fe7e7bbd430d79193452a3c200a385a22febd4adbfa9637` |
| `3e51c7b` | `tests/external/autoscaler` e `tests/external/redis-queue`, entrambi 0.1.0 | `64f3774c698e24f2306e602eb0d9a7d0f3fa54e12b0687bbc797600a624c28d8` |

Con `python3 tests/external/verify.py` le richieste HTTP hanno raggiunto la coda esterna e l'autoscaler simulato ha richiesto due repliche. Il test copre anche la risoluzione di una directory temporanea attraverso un link simbolico su macOS.

### Verifiche ancora aperte

- Ripetere su Linux la pubblicazione tra filesystem distinti e la prova Java senza code con immagine native.
- Eseguire il workflow manuale `mixed-distribution.yml` con le revisioni Rust e plugin in un ambiente Linux con daemon Docker dedicato. Il job verifica la baseline 0.1.7 e il candidato.
- Verificare su un cluster gestito da NanoLab persistenza, avvio e raccolta delle misure reali. Ripetere la calibrazione per il nuovo intervallo temporale prima di confrontare le serie.
- Il plugin pubblicato e le versioni nei consumer restano invariati.

## Ordine e dipendenze

| Stato | Milestone e repository | Risultato che ne consente la chiusura |
|---|---|---|
| Verificata localmente | [M1 · Assembly](2026-12-13-nanofaas-assembly-rust.md) · Rust | Server e CLI della stessa revisione diventano visibili insieme, anche in `dist/`. Un errore lascia la destinazione riutilizzabile. |
| Verificata localmente | [M2 · Verifica delle ricette](2026-12-13-nanofaas-verifica-ricette.md) · Java e Rust | La distribuzione rifiuta prove parziali o mancanti. La CLI resta isolata. Il punto 2.4 tratta separatamente il core senza code. La verifica corrente contro Java affianca il riferimento fissato. |
| Verificata localmente | [M3 · Isolamento dei moduli](2026-12-13-nanofaas-confini-rust.md) · Rust | I processi composti usano i crate selezionati senza includere direttamente le implementazioni dei moduli. Test e sviluppo diretto restano disponibili. |
| Prove locali | [M4 · Telemetria](2026-12-13-nanofaas-telemetria-code.md) · Java, Rust e NanoLab | Stesso istante di ingresso, attivazione esplicita, coppie misurabili e calibrazione compatibile. |
| Integrazione aperta | [M5 · Packaging e deploy](2026-12-13-nanofaas-deploy-helm.md) · Java, Rust e plugin | Contratti di avvio verificati su entrambi i runtime, integrazione Linux e prova di deploy documentata. |

Partire da M1. La prova Java 2.1 è indipendente e può procedere mentre compila Rust. M2.2 usa M1, M3 usa le protezioni di M2. Le fixture di M4 e il rendering di M5 possono essere preparati prima. Integrare le modifiche al percorso critico dopo M3 e prima delle misure. Non dichiarare conclusa l’integrazione su cluster sulla base del solo rendering.

## Decisioni per l’esecuzione

1. **Sviluppo veloce e consegna verificata.** Mantenere i test filtrati e la compilazione diretta per lo sviluppo. Verificare sempre le ricette di distribuzione. L’assembly YAML Rust diventa più lento. L’obiettivo è intercettare il fallimento prima di pubblicare anche un solo componente.
2. **Identità e selezione.** Verificare esclusivamente i moduli risolti dalla ricetta. Un modulo ufficiale segue la versione del proprio core. Una sorgente esterna conserva origine, versione e revisione proprie. L’ID da solo non identifica un fork. Applicare i vincoli di composizione. Non introdurre scansioni fuori selezione o un tetto ai crate.
3. **Confini.** Preservare le librerie scheduler separate. Il server Java senza strategie esclude il motore delle code come quello Rust. Il core conserva i retry diretti. Nei moduli esterni Java senza dichiarazione esplicita il motore resta incluso per compatibilità. Mantenere test ed estensioni nei moduli, comprese le estensioni noop e le API prive di nuovi tipi. L’host conserva cablaggio e test trasversali.
4. **Compatibilità dei dati.** Per i nuovi runtime adottare `it.unimib.datai.nanofaas.scheduler.QueueObservation`, default OFF. La selezione storica resta disponibile in NanoLab per i dati precedenti. Il cambio di default è osservabile in Rust. Non confrontare serie vecchie e nuove come se misurassero lo stesso intervallo.
5. **Distribuzione.** Conservare Java come default del chart. Aggiungere un profilo Rust guidato dal manifest. Il tag Java predefinito segue la versione dell’applicazione nel chart. Il supporto al builder rimane esplicito. Nessuna pubblicazione del plugin, immagine o release è compresa nella pianificazione.

## Preparazione e disciplina dei branch

| Alias | Repository | Base verificata | Branch locale |
|---|---|---|---|
| `J` | Nanofaas/nanofaas | `970fc91f4` | `fix/verified-recipes-and-runtime` |
| `R` | Nanofaas/nanofaas-rust | `22778ae` | `fix/verified-modular-distributions` |
| `P` | Nanofaas/nanofaas-gradle-plugin | `2325326` (0.1.7) | `fix/rust-image-validation` |
| `N` | miciav/nanolab | `9ee4b9a9` | `fix/queue-observation-contract` |

- [x] Al momento dell’esecuzione aggiornare i riferimenti remoti. Verificare eventuali differenze dalle basi sopra. Il checkout Java di pianificazione è su un ramo precedente. Creare worktree separati da `origin/main`, senza riutilizzare i rami delle PR integrate. Preservare file e modifiche locali.
- [x] Definire `J`, `R`, `P`, `N` come percorsi assoluti dei nuovi worktree. I comandi vanno eseguiti dalla radice del progetto del task, in Bash. Creare una directory nuova per ogni prova di distribuzione con `OUT=$(mktemp -d)`. Prima dei test Cargo offline eseguire `cargo fetch --locked` e preparare le cache dei manifest separati. Eseguire i test di distribuzione sul commit locale pulito o su una fixture isolata.
- [x] Per ogni modifica leggere le istruzioni della repository. Consultare GitNexus prima di tracciare dipendenze e valutare l’impatto upstream prima degli edit. Segnalare HIGH o CRITICAL prima di agire. Per UNKNOWN riesaminare chiamanti e riferimenti testuali. Usare il refactoring semantico per rinominare simboli.
- [ ] Ogni task segue prova rossa, modifica minima, prova verde, revisione e commit. Se la build richiede un checkout pulito usare prima le fixture, poi riprovare il commit locale. Prima del commit controllare diff, staging esplicito dei soli file del task e `detect_changes(scope="all")` per i repository indicizzati. Ripetere risultati parziali o troncati. Ogni task indica un messaggio di commit, da adattare alla singola famiglia o repository.
- [x] Delegare a modelli meno costosi fixture, casi negativi, controlli XML e documentazione. Riservare al responsabile la gestione di concorrenza, contratti pubblici, sviluppo del percorso critico e revisione finale. Nessuna modifica concorrente allo stesso file fra agenti.
- [ ] Registrare per ogni verifica SHA, prodotto, selezione completa di origini, comando, conteggi, esclusioni motivate, digest ed esito. Distinguere le prove su componenti, sui processi, su container e su cluster. Un comando con zero casi non attesta un test.

## Consegna

- [ ] Chiudere ogni milestone localmente con i test mirati. Tenere separati i commit in modo da poter ritirare il singolo cambiamento senza toccare il lavoro altrui. Se fallisce un controllo identificare il primo commit responsabile e correggere prima di procedere con le parti dipendenti.
- [x] Prima del push eseguire su Java `./gradlew test --continue`, `./gradlew releaseChecks -PcontrolPlaneModules=all` e le otto ricette di `scripts/verify-java-selection.py`. Su Rust eseguire `cargo fmt --all -- --check`, `cargo test --locked --workspace --no-fail-fast`, `sh scripts/check_architecture.sh`, `python3 scripts/test-recipe-isolation.py` e la matrice di composizioni. Sul plugin eseguire `./gradlew test`. In NanoLab eseguire `uv run --package nanolab pytest packages/nanolab/tests/one_shot`. Documentare eventuali parti che richiedono l’ambiente dedicato.
- [ ] Confrontare ciascun branch con `origin/main` tramite `git diff --check origin/main...HEAD`, `git diff --stat origin/main...HEAD` e GitNexus in modalità compare. Escludere binari, cache e dati di laboratorio. Preparare una sola PR finale per repository modificato, senza push intermedi. Collegare le PR e indicare le revisioni testate insieme.
- [ ] Evitare dipendenze da branch locali in main. Collaudare dapprima con il plugin pubblicato e poi con l’included build. Un eventuale nuovo rilascio del plugin e l’aggiornamento della versione nei consumer sono interventi separati. Seguire le CI fino al risultato e indicare chiaramente le verifiche di ambiente ancora aperte.
