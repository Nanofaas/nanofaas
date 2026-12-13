# M5 · Packaging e deploy con Helm Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Distribuire le immagini Java e Rust con lo stesso chart e controllare il processo realmente avviato.

**Architecture:** Il chart conserva Java come default. Per Rust, un file di valori derivato dal manifest configura capacità e moduli del server. La validazione statica resta separata dai vincoli del builder di immagini.

**Tech Stack:** Helm, Kubernetes, Java 25, plugin Gradle 0.1.7 per la baseline, Rust 1.100.1, Linux, Docker, Python 3.12+.

**Spec:** [Audit](../../audits/2026-12-13-nanofaas-audit.md) · [Decisioni trasversali e consegna](2026-12-13-nanofaas-workflows.md)

## Global Constraints

- Usare i percorsi Java, Rust e plugin indicati nell’indice. Ambiente Docker locale dedicato, nessun push verso registry. Cluster e VM restano sotto la gestione di NanoLab.
- Un solo pod, strategia `Recreate`, UID e GID 65532, percorsi persistenti esistenti. Porte di default 8080 e 8081. Il comando `--dump-config` non avvia il servizio.
- Conservare il formato nativo Rust schema v1, la ricetta Gradle schema v2, `package-report.json` dello script locale e `distribution.json` del plugin. Rifiutare i manifest che non corrispondono al binario.

## Review Focus

- Chart Java preesistente → stesso avvio JVM e native (5.1).
- Rust senza code o P2P → nessuna variabile opzionale estranea (5.1).
- Override porte e capacità → servizio raggiungibile, limite applicato (5.1 e 5.3).
- Host macOS → validazione disponibile e assembly immagine bloccato prima della build (5.2).
- Archivio incoerente o volume in sola lettura → errore esplicito, niente falsa readiness (5.3).

---

### Task 5.1 · Produrre input di avvio coerenti con il binario

**Files**

- Java — modificare `deploy/helm/nanofaas/{values.yaml,values.schema.json,README.md,templates/control-plane-deployment.yaml}`, creare `deploy/helm/nanofaas/templates/_control-plane-runtime.tpl`.
- Creare `scripts/rust-helm-values.py` e `scripts/tests/test_helm_rust.py`. Conservare i test in `scripts/tests/test_helm_control_plane_contract.py` e `scripts/tests/test_helm_chart.py`.

**Interfaces**

- Ingresso — Directory con `nanofaas-control-plane` e `artifact-manifest.json` di M1/M2. `effectiveModules`, `requestedModules`, `moduleSources`, `binarySha256`, repository e tag immagine espliciti.
- Uscita — `python3 scripts/rust-helm-values.py ARTIFACT_DIR --repository NAME --tag TAG` scrive JSON compatibile con `helm -f`. Nuovi valori `controlPlane.runtime` (`java` o `rust`) e `controlPlane.modules` (identità effettive).

- [ ] Scrivere la regressione con queste asserzioni.

```python
# test_rust_rendered_config, core e due code
assert "JAVA_TOOL_OPTIONS" not in env and not any(a.startswith("-D") for a in args)
assert "NANOFAAS_P2P_SHAREFUNCTIONS" not in env
assert ("NANOFAAS_SCHEDULER_STRATEGY" in env) == has_queue
assert config["api_listen"] == "0.0.0.0:18080"
assert config["management_listen"] == "0.0.0.0:18081"
assert config["ingress_body_bytes"] == 64
```

- [ ] Eseguire prima della modifica. Generare prima i due binari Rust dalla radice Rust con `cargo run --locked -p xtask -- build --verify --profile dev --preset core --output "$OUT/core"` e ripetere con `--modules async-queue,sync-queue` al posto di `--preset core` e output `"$OUT/queues"`. Con `export RUST_CORE_DIR="$OUT/core" RUST_QUEUES_DIR="$OUT/queues"` e dalla radice Java, passare gli argomenti e le variabili del manifest renderizzato a `--dump-config`. Oggi Rust rifiuta `-Dreactor.netty.ioWorkerCount=1`.

```sh
helm lint deploy/helm/nanofaas
python3 -m pytest scripts/tests/test_helm_rust.py scripts/tests/test_helm_chart.py scripts/tests/test_helm_control_plane_contract.py
```

- [ ] Prima di emettere i valori verificare hash, coerenza della selezione e presenza dell’origine. Preservare l’identità completa. Per capacità di moduli esterni sconosciute richiedere mapping esplicito, senza indovinarle dal nome.
- [ ] Separare i soli blocchi di argomenti e ambiente. Impostare `--listen` e `--management-listen` con gli indirizzi indicati e le porte del Service. Mantenere `NANOFAAS_REGISTRY_PATH`. Usare i nomi compatti Rust di `crates/control-plane/src/bootstrap/startup_input.rs` per tutti i dodici limiti. Nessuna opzione JVM. Non emettere P2P o strategia per moduli assenti. Rifiutare una strategia esplicita incompatibile.
- [ ] Provare default e override 18080/18081, limite 64, strategia supportata con code, core senza P2P, variabili opzionali non selezionate e digest alterato. Separare i test con binari reali dalle fixture statiche, richiedere entrambi i binari nel job Linux.
- [ ] Ripetere la prova. Rendering Java invariato e test Rust positivi con input effettivi. Le fixture negative falliscono prima dell’avvio. Il chart non deve scegliere automaticamente l’immagine Java per un profilo Rust incompleto.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Render Helm settings for verified Rust control planes`.

### Task 5.2 · Separare il controllo ricetta dai prerequisiti del builder

**Files**

- Plugin — `src/main/java/it/unimib/datai/nanofaas/gradle/RecipeTasks.java`, `src/test/java/it/unimib/datai/nanofaas/gradle/{RecipeRustTest,RecipePluginTest}.java`, `README.md`.
- Rust — aggiornare gli esempi in `README.md` dopo la prova con plugin incluso localmente.

**Interfaces**

- Ingresso — `RecipeTasks.hostProblem`, `RecipeRust.validate`, `RecipeRust.assemble`.
- Uscita — `static boolean needsImageBuilder(boolean stage, boolean assemble, boolean publish)` in `RecipeTasks`. Applicare la condizione al ramo Rust che produce l’immagine.

- [ ] Scrivere la regressione con queste asserzioni.

```java
// rustValidationDoesNotRequireImageBuilder
assertFalse(RecipeTasks.needsImageBuilder(false, false, false));
assertTrue(RecipeTasks.needsImageBuilder(true, false, false));
assertTrue(RecipeTasks.needsImageBuilder(false, true, false));
assertTrue(RecipeTasks.needsImageBuilder(false, false, true));
```

- [ ] Eseguire prima della modifica. Aggiungere un test del grafo con host macOS simulato. Il plugin pubblicato oggi rifiuta già `validateRecipe` per la ricetta mista con immagine.

```sh
./gradlew test --tests '*RecipeRustTest' --tests '*RecipePluginTest'
```

- [ ] Lasciare la risoluzione dei vincoli Rust in validate. Per grafi con stage, assemble o publish mantenere il controllo Linux prima delle compilazioni e la diagnosi esistente. Conservare le regole del native Java, compreso il builder container.
- [ ] Dal checkout Java confrontare `./gradlew validateRecipe -Precipe="$R/recipes/gradle/local-demo-rust.yaml" -PnanofaasRustDir="$R" -PnanofaasGradlePluginDir="$P"` e lo stesso comando con `assembleRecipe --dry-run`. Verificare anche la combinazione validate più assemble.
- [ ] Ripetere la prova. Validazione possibile su host supportato dal toolchain. Il builder di immagini Rust resta Linux. Il cambio di default richiede un successivo rilascio del plugin, esterno a questo piano.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Defer Rust image host checks to packaging tasks`.

### Task 5.3 · Verificare il percorso misto end-to-end su Linux

**Files**

- Java — creare `scripts/test-mixed-distribution.py`, `.github/workflows/mixed-distribution.yml` e aggiornare `docs/testing.md`.
- Rust — consumare `recipes/gradle/local-demo-rust.yaml`, `scripts/test-core-image-local.sh`, `scripts/package-control-plane-image.sh` e `crates/control-plane/src/core/http/management.rs`.

**Interfaces**

- Ingresso — SHA fissati dei checkout, variabili `R`, `P`, `RUST_CORE_DIR`, `RUST_QUEUES_DIR`. Usare l’immagine mista con il backend locale previsto dalla ricetta.
- Uscita — `python3 scripts/test-mixed-distribution.py --rust-root "$R" --distribution build/recipes/local-demo-rust/distribution.json` produce un riepilogo di revisioni, digest, probe, limiti e persistenza.

- [ ] Scrivere la regressione con queste asserzioni.

```python
# test_mixed_distribution, sia valore standard sia override
assert actual_digest == expected_digest
assert readiness.status == liveness.status == 200
assert oversized_body.status == 413
assert function_after_restart == function_before_restart
assert not readonly_catalog_accepted
```

- [ ] Eseguire prima della modifica. Iniziare dalle fixture negative con manifest di un altro binario e mount non scrivibile. Oggi le verifiche di composizione non esercitano questo percorso integrato.

```sh
./gradlew assembleRecipe -Precipe="$R/recipes/gradle/local-demo-rust.yaml" -PnanofaasRustDir="$R"
python3 scripts/test-mixed-distribution.py --rust-root "$R" --distribution build/recipes/local-demo-rust/distribution.json
```

- [ ] Preparare un job Linux manuale o mirato, senza privilegi di pubblicazione, con checkout fissati. Usare il plugin pubblicato come baseline e ripetere sul plugin candidato con `-PnanofaasGradlePluginDir="$P"`. Produrre core e due code con `build --verify` in directory nuove per 5.1.
- [ ] Usare una rete Docker dedicata con backend di test isolato. Renderizzare il Deployment, applicarne argomenti, ambiente, utente e volume. Da un secondo container interrogare API e `/actuator/health/{readiness,liveness}`. Provare 153 byte con limite 64, una funzione LOCAL, riavvio a volume conservato e rifiuto della scrittura su volume read-only.
- [ ] Controllare anche l’archivio core con `sh scripts/test-core-image-local.sh "$TEST_DOCKER_SOCKET" "$RUST_CORE_DIR"` dal repository Rust. Non usare l’archivio locale come sostituto della distribuzione Gradle. Eliminare soltanto risorse create dal test.
- [ ] Registrare la distinta per NanoLab. La prova in Kubernetes si svolge in un ambiente già predisposto sotto gestione NanoLab. Registrare separatamente il risultato di rete Docker e quello del cluster.
- [ ] Ripetere la prova. Digest e identità coincidono, health e persistenza superati con UID di produzione. La prova su cluster resta esplicitamente aperta se manca l’ambiente.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Exercise mixed Linux packaging and runtime configuration`.
