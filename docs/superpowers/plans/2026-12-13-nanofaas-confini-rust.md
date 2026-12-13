# M3 · Isolamento dei moduli Rust Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Far compilare la logica di ogni modulo nel crate che la possiede e lasciare all’host gli adattatori del processo.

**Architecture:** Separare la compilazione diretta per lo sviluppo da quella della ricetta, dove xtask inserisce vere dipendenze Cargo. Migrare per famiglia con un inventario decrescente delle inclusioni dirette. Ogni famiglia ha una propria prova di rifiuto.

**Tech Stack:** Rust 1.100.1, Cargo, xtask, Python 3.12+, protoc su Linux per containerd.

**Spec:** [Audit](../../audits/2026-12-13-nanofaas-audit.md) · [Decisioni trasversali e consegna](2026-12-13-nanofaas-workflows.md)

## Global Constraints

- Repository Rust. M2 fornisce la verifica della distribuzione. Mantenere i 13 moduli ufficiali attuali, senza imporre un limite numerico a quelli futuri.
- Per ogni ID, `M` indica `platform/modules/<id>`. Conservare `api/mod.rs`, `src/lib.rs`, `cli/mod.rs`, `tests/{api,server,cli}.rs`, `module.properties` e le prove locali aggiuntive.
- Preservare workspace core privo di dipendenze opzionali obbligatorie. Vietati nuovi cicli, dipendenze dai binari host e spostamenti di logica nel core per il solo scopo di superare il controllo.
- Non riscrivere gli SDK. Preservare i vincoli sui provider, le origini esterne e la compatibilità della CLI. Nessuna modifica al protocollo di scheduling.

## Review Focus

- Modulo fuori selezione fisicamente assente → nessun accesso al suo manifest (3.1).
- Crate compilato ma file incluso direttamente nella composizione → fallimento (3.1).
- Motore duplicato o regressione nelle allocazioni del wait estimator → fallimento (3.2).
- Un provider trascina un altro backend o le dipendenze CLI → fallimento (3.3).
- CLI ridotta con comando estraneo o implementazione server → fallimento (3.4).

---

### Task 3.1 · Inventario e limite alle inclusioni di produzione

**Files**

- Modificare `scripts/check_selected_crates.py`, `scripts/test-recipe-isolation.py`, `docs/architecture/selected-modules.md`. Creare `scripts/host-module-paths.json`.
- Analizzare `crates/control-plane/src/{lib.rs,bootstrap/state.rs}` e `crates/cli/src/{main,admin,client}.rs` e i relativi moduli attivi.

**Interfaces**

- Ingresso — `check(root, selected, external)` e `xtask/src/composition.rs` con `composed_modules`.
- Uscita — `host_paths(root: Path, selected: list[str], side: str) -> set[tuple[str,str]]` restituisce coppie host/sorgente attive nella composizione. Inventario con lato, ID, percorsi e task di rimozione.

- [ ] Scrivere la regressione con queste asserzioni.

```python
# selected_path_mutations nel self-test
assert new_include in actual - allowed
assert not (active_test_only | direct_development_only) & actual
assert not check(sparse_root, ["async-queue"])
assert check(root_with_new_include, ["async-queue"])
```

- [ ] Eseguire prima della modifica. Aggiungere in una fixture un `#[path]` di produzione verso un file selezionato già compilato nel crate. Oggi la sola presenza del crate non esclude questa duplicazione.

```sh
python3 scripts/check_selected_crates.py --self-test
python3 scripts/test-recipe-isolation.py
```

- [ ] Derivare l’inventario dai file effettivi. Separare i rami `cfg(test)` e `not(composed_modules)` dai rami attivi. Verificare anche `include!` e percorsi relativi normalizzati. Usare le informazioni della composizione e i controlli sintattici esistenti, evitando di dedurre i cfg dalle righe vicine.
- [ ] Rifiutare nuove inclusioni, eccezioni non più usate per i moduli selezionati e righe senza proprietario. Non aprire i sorgenti esclusi. Tenere un inventario globale solo nella verifica architetturale completa. Per 3.2–3.4 estendere `scripts/test-recipe-isolation.py` con le asserzioni di ogni famiglia e applicare le verifiche di `scripts/check_selected_crates.py` alle sole sorgenti selezionate.
- [ ] Per ciascuna famiglia dei passi successivi rimuovere prima le sue righe e verificare che la diagnosi mostri file e lato esatti. Non consentire di riaggiungerle per ottenere il verde.
- [ ] Ripetere la prova. Il difetto introdotto è respinto, i rami di solo test e lo sviluppo diretto sono ammessi. Passa la copia con modulo escluso invalido.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Track remaining host includes by selected Rust module`.

### Task 3.2 · Separare code, capacità e configurazione

**Files**

- Modificare `crates/control-plane/src/lib.rs`, `crates/control-plane/tests/sync_wait_estimator_allocations.rs`, `xtask/src/composition.rs`, `scripts/host-module-paths.json`.
- Per `sync-queue`, `async-queue`, `runtime-config`, `concurrency-control`, `autoscaler`, `build-metadata`, `forecasting`, `forecasting-wasm` usare i file di 3.1, `M/src/lib.rs`, `M/Cargo.toml` e `M/tests/server.rs`. Iniziare con `sync-queue/src/sync_wait_estimator.rs`.

**Interfaces**

- Ingresso — Alias delle strategie già protetti da `cfg`, `EpochTime`, `WaitEstimator`, `runtime_config`, API di capacità esistenti.
- Uscita — Il crate `nanofaas_sync_queue` esporta `sync_wait_estimator::{EpochTime, WaitEstimator}` solo lato server. Le altre famiglie espongono i simboli usati dal relativo adattatore senza allargare le API pubbliche del core.

- [ ] Scrivere la regressione con queste asserzioni.

```python
# test-recipe-isolation.py, per ciascuna composizione
assert not (family_paths & host_paths(root, selected, "server"))
assert compiled_modules == set(selected)
assert ("nanofaas-scheduler" in server_units) == has_queue
```

- [ ] Eseguire prima della modifica. Tolte le righe della famiglia, il controllo elenca lo stimatore e i sorgenti applicativi ancora letti dall’host.

```sh
cargo test --locked -p nanofaas-control-plane --no-default-features --features sync-queue --test sync_wait_estimator_allocations
cargo run --locked -p xtask -- build --verify --profile dev --modules async-queue,sync-queue,runtime-config --output "$OUT/queues"
python3 scripts/test-recipe-isolation.py
```

- [ ] Ripetere il ciclo per un solo ID per volta. Nel profilo composto usare il crate tramite import, mantenere il fallback di sviluppo dietro `not(composed_modules)`. Trasferire le regole del dominio in `M/src/` e tenere solo la traduzione dei tipi host nel control plane.
- [ ] Far usare alla prova di allocazione lo stimatore del crate nella composizione. Mantenere i test HTTP nel modulo e il lancio dall’host. Ripetere le verifiche di switch, ordine, retry e saturazione della capacità.
- [ ] Eseguire in aggiunta le selezioni core, async, sync, config e combined di `.github/workflows/ci.yml` con una nuova destinazione per ciascuna. Non modificare moduli già conformi.
- [ ] Ripetere la prova. Zero inclusioni residue per gli ID migrati, test dello stimatore e delle strategie superati, un solo scheduler dove previsto.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Compile selected queue and policy code through module crates`.

### Task 3.3 · Separare provider, P2P e offload

**Files**

- Modificare `crates/control-plane/src/{lib.rs,bootstrap/state.rs}`, `scripts/host-module-paths.json`, `xtask/src/composition.rs`.
- Per `k8s-deployment-provider`, `container-deployment-provider`, `containerd-deployment-provider`, `p2p-discovery`, `offload` usare il censimento di 3.1, `M/src/lib.rs`, `M/Cargo.toml`, `M/tests/server.rs`. Prime unità `kubernetes_retry.rs` e `offload_workload_hash.rs` nei rispettivi `src/`.

**Interfaces**

- Ingresso — Le funzioni `backoff(retry_index: u32) -> Duration` e `workload_hash(input: &RawValue) -> Result<String, WorkloadHashError>` e i contratti già disponibili in `platform/core/core-api`.
- Uscita — Stesse firme esposte dal proprietario lato server. Adattatori privati del processo in `crates/control-plane/src/modules/` senza import di sorgenti di implementazione nella build composta.

- [ ] Scrivere la regressione con queste asserzioni.

```python
# test-recipe-isolation.py, ripetere una volta per provider
assert linked_providers == {provider}
assert not (server_features & {"cli", "test-support"})
assert not (family_paths & host_paths(root, selected, "server"))
```

- [ ] Eseguire prima della modifica. La rimozione delle eccezioni di ogni famiglia rende visibili i file ancora importati, anche se Cargo produce il crate.

```sh
python3 scripts/test-recipe-isolation.py
sh scripts/check_architecture.sh
cargo run --locked -p xtask -- build --verify --profile dev --modules k8s-deployment-provider --output "$OUT/k8s"
```

- [ ] Una famiglia per commit. Partire dagli algoritmi senza dipendenze dall’host. Aggiungere solo le dipendenze Cargo effettive sotto `server`. Trasferire la gestione specifica delle risorse al provider. Iniettare i servizi del processo tramite i contratti già presenti e separare i tipi privati dagli input dell’algoritmo.
- [ ] Per P2P e offload migrare in ordine codec, stato, orchestrazione e trasporto. Conservare nel processo solo la traduzione HTTP e gli adattatori alle risorse dell’host. Per ogni estrazione verificare gli oracoli esistenti, timeout, rilascio risorse e percorsi di errore.
- [ ] Ripetere il comando xtask per ciascuno degli altri due provider e per `offload` e `p2p-discovery,offload`. Ripetere i tre profili estesi del job `providers` di CI, uno alla volta. Se occorre un contratto di dominio nuovo, precisare prima tipi e proprietà in una scheda locale della famiglia e testarne la compatibilità.
- [ ] Ripetere la prova. Ogni provider è verificato separatamente. Nessuna inclusione di produzione server residua nella composizione. I test HTTP e il core senza provider passano.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Isolate provider and coordination implementations from the host`.

### Task 3.4 · Separare client e comandi CLI

**Files**

- Modificare `crates/cli/src/{main,admin,client}.rs`, `M/cli/{mod,command,client}.rs` dove censiti, `platform/modules/p2p-discovery/cli/host_command.rs`, `M/tests/cli.rs`, `scripts/host-module-paths.json`, `scripts/check_selected_crates.py`.

**Interfaces**

- Ingresso — La CLI possiede trasporto, input e output. I comandi del modulo ricevono dati e accesso alle operazioni richieste.
- Uscita — Ogni estensione è consumata tramite `nanofaas_<id>::cli` nel profilo composto. I noop conservano `COMMANDS.is_empty()`. Nessun nuovo crate per singola estensione.

- [ ] Scrivere la regressione con queste asserzioni.

```python
# cli_composition nel test di isolamento
assert host_paths(root, selected, "cli") == set()
assert "enqueue" not in core_help
assert "enqueue" in admin_help
assert not linked_server_features
```

- [ ] Eseguire prima della modifica. L’inclusione diretta di `async-queue/cli/command.rs` nella CLI composta deve far fallire la prova.

```sh
cargo test --locked -p nanofaas-cli --all-features
python3 scripts/test-recipe-isolation.py
python3 scripts/check_selected_crates.py --self-test
```

- [ ] Partire da `enqueue`. Tenere gli `impl ControlPlaneClient` nel crate proprietario del tipo. Spostare nel modulo la costruzione della richiesta, il controllo delle capacità e la gestione della risposta, esponendo solo i dati o callback necessari. Conservare help, errori, header e codici di uscita.
- [ ] Ripetere per runtime-config, build-metadata, sync-queue, forecasting, P2P e offload. Verificare i noop. Rimuovere l’inventario temporaneo se vuoto e mantenere il controllo con insieme ammesso vuoto.
- [ ] Eseguire il job CLI di M2 sulle tre ricette e il test della coppia esterna `python3 tests/external/verify.py`. Rieseguire `sh scripts/check_architecture.sh`.
- [ ] Ripetere la prova. Help ridotto corretto, prove API e CLI superate. Nessun `#[path]` di produzione verso moduli attivo nelle due composizioni.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Consume selected CLI commands through their module crates`.
