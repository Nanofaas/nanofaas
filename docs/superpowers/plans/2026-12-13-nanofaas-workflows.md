# NanoFaaS · piano di lavoro dopo l’estrazione dello scheduler

**Stato** — approvato il 13 dicembre 2026. Esecuzione in corso su worktree separati.

**Obiettivo** — verificare che la distribuzione consegnata corrisponda ai moduli richiesti, sia avviabile e consenta un confronto attendibile tra Java e Rust.

**Base** — [Audit riproducibile](../../audits/2026-12-13-nanofaas-audit.md). I problemi di assembly parziale, filtro Java e configurazione Helm sono stati riprodotti. L’ordine di consegna degli eventi Java è un rischio da verificare. La parità funzionale dello scheduler già verificata resta la baseline.

## Ordine e dipendenze

| Stato | Milestone e repository | Risultato che ne consente la chiusura |
|---|---|---|
| [ ] | [M1 · Assembly](2026-12-13-nanofaas-assembly-rust.md) · Rust | Server e CLI della stessa revisione diventano visibili insieme, anche in `dist/`. Un errore lascia la destinazione riutilizzabile. |
| [ ] | [M2 · Verifica delle ricette](2026-12-13-nanofaas-verifica-ricette.md) · Java e Rust | La distribuzione rifiuta prove parziali o mancanti. La CLI resta isolata. Il punto 2.4 tratta separatamente il core senza code. La verifica corrente contro Java affianca il riferimento fissato. |
| [ ] | [M3 · Isolamento dei moduli](2026-12-13-nanofaas-confini-rust.md) · Rust | I processi composti usano i crate selezionati senza includere direttamente le implementazioni dei moduli. Test e sviluppo diretto restano disponibili. |
| [ ] | [M4 · Telemetria](2026-12-13-nanofaas-telemetria-code.md) · Java, Rust e NanoLab | Stesso istante di ingresso, attivazione esplicita, coppie misurabili e calibrazione compatibile. |
| [ ] | [M5 · Packaging e deploy](2026-12-13-nanofaas-deploy-helm.md) · Java, Rust e plugin | Contratti di avvio verificati su entrambi i runtime, integrazione Linux e prova di deploy documentata. |

Partire da M1. La prova Java 2.1 è indipendente e può procedere mentre compila Rust. M2.2 usa M1, M3 usa le protezioni di M2. Le fixture di M4 e il rendering di M5 possono essere preparati prima. Integrare le modifiche al percorso critico dopo M3 e prima delle misure. Non dichiarare conclusa l’integrazione su cluster sulla base del solo rendering.

## Decisioni per l’esecuzione

1. **Sviluppo veloce e consegna verificata.** Mantenere i test filtrati e la compilazione diretta per lo sviluppo. Verificare sempre le ricette di distribuzione. L’assembly YAML Rust diventa più lento. L’obiettivo è intercettare il fallimento prima di pubblicare anche un solo componente.
2. **Identità e selezione.** Verificare esclusivamente i moduli risolti dalla ricetta. Un modulo ufficiale segue la versione del proprio core. Una sorgente esterna conserva origine, versione e revisione proprie. L’ID da solo non identifica un fork. Applicare i vincoli di composizione. Non introdurre scansioni fuori selezione o un tetto ai crate.
3. **Confini.** Preservare le librerie scheduler separate. Oggi Java impacchetta il motore anche senza code, ma non lo istanzia. Rust lo esclude. Il task 2.4 propone di escluderlo anche dal server Java privo di strategie e mantenere i retry diretti. È una decisione separata dalla correzione del filtro. Mantenere test ed estensioni nei moduli, comprese le estensioni noop e le API prive di nuovi tipi. L’host conserva cablaggio e test trasversali.
4. **Compatibilità dei dati.** Per i nuovi runtime adottare `it.unimib.datai.nanofaas.scheduler.QueueObservation`, default OFF. La selezione storica resta disponibile in NanoLab per i dati precedenti. Il cambio di default è osservabile in Rust. Non confrontare serie vecchie e nuove come se misurassero lo stesso intervallo.
5. **Distribuzione.** Conservare Java come default del chart. Aggiungere un profilo Rust guidato dal manifest. Il profilo Rust e la chiave di telemetria sono proposte di questo piano. Il supporto al builder rimane esplicito. Nessuna pubblicazione del plugin, immagine o release è compresa nella pianificazione.

## Preparazione e disciplina dei branch

| Alias | Repository | Base verificata | Branch locale proposto |
|---|---|---|---|
| `J` | Nanofaas/nanofaas | `970fc91f4` | `fix/verified-recipes-and-runtime` |
| `R` | Nanofaas/nanofaas-rust | `22778ae` | `fix/verified-modular-distributions` |
| `P` | Nanofaas/nanofaas-gradle-plugin | `2325326` (0.1.7) | `fix/rust-image-validation` |
| `N` | miciav/nanolab | `9ee4b9a9` | `fix/queue-observation-contract` |

- [x] Al momento dell’esecuzione aggiornare i riferimenti remoti. Verificare eventuali differenze dalle basi sopra. Il checkout Java di pianificazione è su un ramo precedente. Creare worktree separati da `origin/main`, senza riutilizzare i rami delle PR integrate. Preservare file e modifiche locali.
- [ ] Definire `J`, `R`, `P`, `N` come percorsi assoluti dei nuovi worktree. I comandi vanno eseguiti dalla radice del progetto del task, in Bash. Creare una directory nuova per ogni prova di distribuzione con `OUT=$(mktemp -d)`. Prima dei test Cargo offline eseguire `cargo fetch --locked` e preparare le cache dei manifest separati. Eseguire i test di distribuzione sul commit locale pulito o su una fixture isolata.
- [ ] Per ogni modifica leggere le istruzioni della repository. Consultare GitNexus prima di tracciare dipendenze e valutare l’impatto upstream prima degli edit. Segnalare HIGH o CRITICAL prima di agire. Per UNKNOWN riesaminare chiamanti e riferimenti testuali. Usare il refactoring semantico per rinominare simboli.
- [ ] Ogni task segue prova rossa, modifica minima, prova verde, revisione e commit. Se la build richiede un checkout pulito usare prima le fixture, poi riprovare il commit locale. Prima del commit controllare diff, staging esplicito dei soli file del task e `detect_changes(scope="all")` per i repository indicizzati. Ripetere risultati parziali o troncati. Ogni task indica un messaggio di commit, da adattare alla singola famiglia o repository.
- [ ] Delegare a modelli meno costosi fixture, casi negativi, controlli XML e documentazione. Riservare al responsabile la gestione di concorrenza, contratti pubblici, sviluppo del percorso critico e revisione finale. Nessuna modifica concorrente allo stesso file fra agenti.
- [ ] Registrare per ogni verifica SHA, prodotto, selezione completa di origini, comando, conteggi, esclusioni motivate, digest ed esito. Distinguere le prove su componenti, sui processi, su container e su cluster. Un comando con zero casi non attesta un test.

## Consegna

- [ ] Chiudere ogni milestone localmente con i test mirati. Tenere separati i commit in modo da poter ritirare il singolo cambiamento senza toccare il lavoro altrui. Se fallisce un controllo identificare il primo commit responsabile e correggere prima di procedere con le parti dipendenti.
- [ ] Prima del push eseguire su Java `./gradlew test --continue`, `./gradlew releaseChecks -PcontrolPlaneModules=all` e le otto ricette di `scripts/verify-java-selection.py`. Su Rust eseguire `cargo fmt --all -- --check`, `cargo test --locked --workspace --no-fail-fast`, `sh scripts/check_architecture.sh`, `python3 scripts/test-recipe-isolation.py` e la matrice di composizioni. Sul plugin eseguire `./gradlew test`. In NanoLab eseguire `uv run --package nanolab pytest packages/nanolab/tests/one_shot`. Documentare eventuali parti che richiedono l’ambiente dedicato.
- [ ] Confrontare ciascun branch con `origin/main` tramite `git diff --check origin/main...HEAD`, `git diff --stat origin/main...HEAD` e GitNexus in modalità compare. Escludere binari, cache e dati di laboratorio. Preparare una sola PR finale per repository modificato, senza push intermedi. Collegare le PR e indicare le revisioni testate insieme.
- [ ] Evitare dipendenze da branch locali in main. Collaudare dapprima con il plugin pubblicato e poi con l’included build. Un eventuale nuovo rilascio del plugin e l’aggiornamento della versione nei consumer sono interventi separati. Seguire le CI fino al risultato e indicare chiaramente le verifiche di ambiente ancora aperte.
