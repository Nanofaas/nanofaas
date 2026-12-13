# M1 · Assembly Rust con server e CLI Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Produrre una distribuzione completa in una directory nuova o vuota senza che il server comprometta la costruzione della CLI.

**Architecture:** Le build esistenti producono due componenti in un’area privata ignorata da Git. Una sola operazione rende visibile il risultato con entrambi i manifest dopo il confronto di provenienza.

**Tech Stack:** Rust 1.100.1, Cargo --locked, xtask, Git, serde_json.

**Spec:** [Audit](../../audits/2026-12-13-nanofaas-audit.md) · [Decisioni trasversali e consegna](2026-12-13-nanofaas-workflows.md)

## Global Constraints

- Repository Rust. Checkout iniziale pulito. Mantenere il controllo sui file non tracciati, il blocco delle build e la verifica delle sorgenti esterne.
- Preservare `recipe cli`, il server singolo e i percorsi `control-plane/` e `cli/`. Nessuna modifica alle esclusioni Git per nascondere `dist/`.
- Usare `cargo fetch --locked` prima delle prove offline. Le fixture possiedono le proprie directory e i propri repository temporanei.

## Review Focus

- Output `dist/` nel checkout → due componenti complete (1.1).
- Errore di compilazione CLI → destinazione assente o ancora vuota (1.1).
- Revisione o sorgente esterna diversa tra le build → rifiuto (1.1).
- Destinazione esistente o acquisita da un altro processo → nessuna sovrascrittura (1.2).
- Destinazione su un altro filesystem → nessuna copia parziale visibile (1.2).

---

### Task 1.1 · Costruire entrambe le componenti sulla stessa revisione

**Files**

- Modificare `xtask/src/main.rs`, `xtask/src/lib.rs` e creare `xtask/src/bundle.rs`.
- Aggiungere `xtask/tests/recipe_bundle.rs` con checkout temporaneo, seguendo `xtask/tests/build_fixture.rs`.

**Interfaces**

- Ingresso — `Recipe` risolta una sola volta. Riutilizzare `run_selected_build`, `run_selected_cli`, `read_source_state` e `Selection::check_sources`.
- Uscita — `bundle::assemble(selection: &Selection, profile: Profile, output: &Path, repo: &Path) -> Result<(PathBuf, PathBuf), String>` restituisce i due percorsi finali dei manifest.

- [ ] Scrivere la regressione con queste asserzioni.

```rust
// recipe_bundle::combined_output_in_checkout
assert!(result.status.success());
assert_eq!(server["sourceCommit"], cli["sourceCommit"]);
assert_eq!(server["moduleSources"], cli["moduleSources"]);
assert_eq!(server["effectiveModules"], cli["modules"]);
assert_eq!(server["binarySha256"], xtask::hash_file(&server_binary).unwrap());
assert_eq!(cli["binarySha256"], xtask::hash_file(&cli_binary).unwrap());
// cli_failure_leaves_no_server e changed_revision_is_rejected
assert!(!failed.status.success());
assert!(!output.exists());
```

- [ ] Eseguire prima della modifica. Nel clone pulito eseguire il binario xtask con `recipe assemble --recipe recipes/cli-core.yaml --output dist/cli-core`. Oggi compare `source tree is dirty` dopo il primo manifest.

```sh
cargo test --locked -p xtask --test recipe_bundle
```

- [ ] Usare un clone locale della revisione di prova. Per il caso di errore introdurre nel clone un errore di compilazione della sola CLI e registrarlo in un commit temporaneo. Simulare manifest di revisioni diverse con un test unitario del confronto.
- [ ] Riservare una directory esclusiva dentro `repo/target/`. Eseguire entrambi i builder nei sottopercorsi privati. Confrontare commit, lockfile del repository, profilo, target, identità e versioni con la selezione iniziale. Verificare nuovamente lo stato Git e le sorgenti prima della pubblicazione.
- [ ] Pubblicare la directory completa con rename sullo stesso filesystem. Stampare i percorsi solo dopo il successo. Una guardia ripulisce unicamente lo staging del processo. Testare anche output sotto `target/` e fuori checkout.
- [ ] Ripetere la prova. Le tre destinazioni producono quattro file verificati. Il fallimento CLI e il cambio di revisione non lasciano un server pubblicato.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Stage both Rust recipe components before publishing`.

### Task 1.2 · Proteggere la destinazione e il retry

**Files**

- Modificare `xtask/src/bundle.rs`, `xtask/tests/recipe_bundle.rs`, `README.md`.

**Interfaces**

- Ingresso — Directory verificata da 1.1, destinazione richiesta, `preflight_output(&Path)`.
- Uscita — `publish_bundle(staged: &Path, output: &Path) -> Result<(), String>` in `bundle.rs`.

- [ ] Scrivere la regressione con queste asserzioni.

```rust
// concurrent_publish_has_one_winner
assert_eq!(results.iter().filter(|r| r.is_ok()).count(), 1);
// occupied_output_survives e copy_failure_is_retryable
assert_eq!(std::fs::read(&sentinel).unwrap(), b"keep");
assert!(!failed_output.exists());
assert!(retry.is_ok());
```

- [ ] Eseguire prima della modifica. Provocare un errore di copia dopo il primo file con una fixture e riprodurre il fallimento del rename tra filesystem diversi.

```sh
cargo test --locked -p xtask --test recipe_bundle
cargo test --locked -p xtask --test provenance_review --test build_fixture
```

- [ ] Riservare lo staging finale accanto alla destinazione solo dopo entrambi i controlli di provenienza. Copiare l’intero bundle se necessario, conservare i permessi eseguibili e ricalcolare i digest sulle copie.
- [ ] Serializzare i produttori sulla stessa destinazione con una riserva esclusiva. Ricontrollare la destinazione sotto riserva, rifiutare link o contenuti estranei e usare una sola rinomina locale. Conservare una directory vuota preesistente in caso di errore.
- [ ] Provare due scrittori sincronizzati, output vuoto, file sentinella, errore e retry. Documentare che un output non ignorato riuscito rende il repository sporco per la build successiva.
- [ ] Ripetere la prova. Un solo vincitore, nessun file utente perso, risultati leggibili solo dopo completamento. Ripetere la copia fra due mount Linux quando disponibili.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Protect Rust bundle publication and retries`.
