# Architecture audit #20 Implementation Plan

> **For Claude:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** Reproduce and correct boundary failures in the nine review targets and verify control-plane parity.

**Architecture:** Keep policy with the module that owns the state. Compare Java and Rust through observable HTTP contracts and exercise provider failure and retry in module tests.

**Tech Stack:** Gradle, JUnit, Rust, Cargo, Python, pytest, OpenAPI.

---

## Baseline and verification

- [x] Isolate branches at Java 7f9375930, Rust ff1e179, plugin a4dfec9, NanoLab 59f276cf and platform 3f1e6a1. Count non-merge changes with `git log --no-merges --since=2026-11-21 --format=%h -- FILE`. Follow callers and inspect fault boundaries before changes.
- [x] Java. In SchedulerEngine test a throwing observer followed by another expiration and verify the claim is released. In LocalManagedDeploymentProvider exercise simultaneous operation and cleanup errors. Isolate notification failures and retain cleanup evidence. Run focused Gradle tests in scheduler and local deployment modules.
- [x] NanoLab. Fail reservation and collector shutdown in soak/runtime.py and one_shot/experiment.py. Check soak/acceptance.py with incomplete evidence. Run affected pytest suites, preserve restrictions on resume.
- [x] Plugin. Test RecipeArtifacts with failed metadata inspection after successful push and duplicate platforms. Share receipt and cleanup policy only where identical. Run `./gradlew test`.
- [x] Rust. Separate test lines from invocation/invocation.rs, bootstrap/startup_input.rs and http/api.rs. Trace expiry, parsing and mutation errors. Reproduce PATCH drift in catalog/registry.rs and HTTP tests. Validate before saving, check each managed provider and exercise failed application and retry. Run `cargo test -p nanofaas-control-plane` and provider tests with selected features.
- [x] Platform. Exercise the same live probes against both implementations using scripts/core_contract.py and tests/test_profiles.py. Keep strict schema comparison. Run `python3 -m pytest --rootdir=. -q tests scripts/tests`. Record remaining deployment limitations.
- [x] Review each diff, graph analysis and test evidence. Record what stays together and why. Keep implementation commits separate from this report.

## Esito del 22 dicembre 2026

[Issue di riferimento](https://github.com/Nanofaas/nanofaas/issues/20). Ho misurato i file alle revisioni indicate sopra. Le righe includono commenti e spazi. Per Rust la ripartizione tra produzione e test incorporati è indicativa. Per gli altri linguaggi i test si trovano in file separati. La colonna modifiche conta i commit senza merge dal 21 novembre fino alla revisione di partenza. La frequenza segnala dove conviene controllare la propagazione delle modifiche.

| Componente | Righe produzione / test nel file | Modifiche | Responsabilità, utilizzatori e decisione | Verifica |
|---|---:|---:|---|---|
| Java SchedulerEngine | 1084 / 0 | 1 | Le code sincrone e asincrone condividono la selezione sotto lock. Spostarla nel core imporrebbe questa dipendenza anche senza code. Isolate le notifiche successive alla selezione. | Un osservatore che fallisce lascia proseguire le altre notifiche di scadenza o rimozione. Il permesso provvisorio viene restituito. |
| Java LocalManagedDeploymentProvider | 904 / 0 | 3 | Docker e containerd condividono il lock per funzione e il recupero del proxy. Tenere un solo coordinatore. | Errore di recupero e di pulizia insieme, compresa la stessa eccezione. Si chiude il proxy e si conserva la causa primaria. |
| Rust invocation.rs | ~5289 / 2063 | 3 | Callback e timeout di coda accedevano a esecuzioni già scadute. Riutilizzare la scadenza esistente anche prima del prossimo ciclo di manutenzione. | Completamento tardivo e timeout di coda restituiscono EXECUTION_EXPIRED. Rilascio logico una volta sola, risorsa fisica trattenuta fino al rilascio del guard. Confronto con AttemptCompletion ed ExecutionStore Java. |
| Rust startup_input.rs | ~2316 / 2283 | 4 | Bootstrap e CLI usano la stessa precedenza per configurazione, durate e TTL. Nessuna divergenza riprodotta. Mantenere un solo percorso. | Test di parsing, precedenza e configurazione del processo. |
| Rust http/api.rs | ~3032 / 699 | 8 | Il router Axum decodifica e traduce gli errori. Il registro valida la modifica completa. I provider applicano lo stato desiderato. | PATCH atomica, stato pendente su GET, ripetizione dopo errore e contratto HTTP condiviso. |
| NanoLab soak/runtime.py | 2551 / 0 | 2 | Soak, prerequisiti e prove heap condividono le prenotazioni delle porte. ExitStack ne gestisce la proprietà fino al trasferimento. | Fallimenti durante prenotazione, scrittura dell’intenzione e rilascio. Si tenta la chiusura di tutte le risorse. |
| NanoLab one_shot/experiment.py | 1930 / 0 | 2 | Esperimento e qualificazione dipendono dal raccoglitore. Controllare anche l’intervallo fra ultima lettura e arresto del thread. | Errore tardivo registrato una sola volta durante la chiusura. |
| NanoLab soak/acceptance.py | 1761 / 0 | 0 | Mantenere il verdetto separato dalla lettura delle prove. Correggere il parser condiviso in evidence_validation.py. | Un manifesto troppo annidato produce INCONCLUSIVE. Restano i vincoli sulla ripresa della #28. |
| Plugin RecipeArtifacts.java | 824 / 0 | 12 | RecipeTasks e RecipePlatform usano lo stesso flusso. RecipeImagePush separa il trasporto Docker e Buildx dalla registrazione della pubblicazione. | Fallimento del lancio, digest già pubblicato conservato se l’ispezione fallisce, rifiuto delle piattaforme duplicate. |

### Contratto e dipendenze

La PATCH di una funzione gestita accetta una nuova immagine e sostituisce l’intero ambiente utente. Un campo omesso o nullo mantiene il valore. La CLI Rust reinvia il template esplicito anche se il valore desiderato è già nel catalogo. Il protocollo raccoglie i nomi riservati. Il core non importa le implementazioni dei provider opzionali.

Per una funzione EXTERNAL i due aggiornamenti devono fallire con HTTP 400 anche se la richiesta contiene una modifica valida al timeout. Il controllo successivo legge il timeout originale e verifica che X-Nanofaas-Update-Pending sia false. Queste condizioni sono ora eseguibili in scripts/core_contract.py.

- Docker confronta l’impronta di immagine e ambiente al riavvio. I container precedenti privi di impronta consentono un confronto limitato.
- Containerd salva l’indice di avanzamento e ricrea il posto libero prima di ritirare la replica successiva. I test coprono interruzione e disponibilità di una seconda replica. Con una replica sola è possibile una pausa.
- Kubernetes aggiorna il container function preservando i sidecar. Prima della conferma verifica generazione e indirizzi dei Pod negli EndpointSlice. Richiede il permesso di elencare i Pod. Le variabili impostate manualmente sul container function e assenti dal catalogo vengono rimosse.

### Evidenze e commit locali su audit/architecture-20

| Repository | Commit | Verifiche |
|---|---|---|
| nanofaas-control-plane-java | 33c9f5cb7, 54cda652a | 258 test Gradle fra scheduler e container-deployment-runtime, inclusi i test con eseguibile one-shot. |
| nanofaas-control-plane-rust | dc0126c, 23dc9f4, 993f12c | Core 648 superati e 1 ignorato. CLI e protocollo 130 e 2 ignorati. Inventario degli oracoli e check_architecture.sh superati. Su Linux, test di libreria con containerd 426, Docker 553, Kubernetes 748, code 524. Le suite si sovrappongono. catalog_restart su macOS con Kubernetes 18 e Docker 15. |
| nanolab | ca6d3310 | Linux, selezione pytest con -m "not nanofaas", 6783 superati, 60 saltati e 252 esclusi. Ruff e basedpyright superati. |
| nanofaas-gradle-plugin | 9911a35 | Gradle check offline, 400 test superati. |
| nanofaas | d1455ae | 204 test superati, 4 saltati. Per i test Helm serve accesso a loopback. |

Con cataloghi temporanei e server locali sono passati gli 11 controlli HTTP del core su ciascuno degli otto binari Java e Rust nei profili core, managed, admin e forecasting. Nessuna differenza nel confronto OpenAPI normalizzato. Per managed è stato usato un adattatore che risponde alla sola richiesta di versione Docker. Le prove dei provider usano fixture. Mancano prove di aggiornamento su daemon e cluster reali.

Il test sul limite zero ha ricevuto una volta 400 anziché 201 durante build concorrenti. L’intera suite isolata è passata senza modifiche. La causa non è confermata. Un conflitto di porta nei test Docker non si è ripresentato in serie. Il test Kubernetes sui permessi è stato eseguito come utente senza privilegi.

### Integrazione

La BOM aggiornata punta ai merge di [Java #432](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/432) e [Rust #43](https://github.com/Nanofaas/nanofaas-control-plane-rust/pull/43). La CI Rust ha verificato anche le correzioni delle fixture di riavvio Docker e Kubernetes in `ee1362f`. I test locali precedenti usavano le revisioni della tabella.

[Plugin #29](https://github.com/Nanofaas/nanofaas-gradle-plugin/pull/29) e [NanoLab #151](https://github.com/Nanofaas/nanolab/pull/151) sono indipendenti. La versione pubblicata del plugin nella BOM resta invariata.
