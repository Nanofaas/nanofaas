# M2 · Verifica delle ricette Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Rendere affidabile la prova dei test per il prodotto e la composizione richiesti.

**Architecture:** Java usa l’evento di test della singola invocazione Gradle e la lista delle suite dovute. Rust risolve una sola selezione e usa lo stesso verificatore da YAML e dal comando chiamato da Gradle.

**Tech Stack:** Gradle Wrapper, Java 25, JUnit, Python 3.12+, Rust 1.100.1, Cargo.

**Spec:** [Audit](../../audits/2026-12-13-nanofaas-audit.md) · [Decisioni trasversali e consegna](2026-12-13-nanofaas-workflows.md)

## Global Constraints

- M1 precede il percorso bundle. 2.1 è indipendente. Mantenere il plugin 0.1.7 per questa milestone.
- Nessuna scansione di moduli esclusi. Le identità esterne includono l’origine. Conservare vincoli, versioni e test delle estensioni noop.
- Le prove rapide di sviluppo restano filtrabili. La verifica di ricetta deve produrre evidenza fresca. I conteggi storici sono un confronto diagnostico.

## Review Focus

- Filtro su un solo metodo o classe → verifica distribuzione negativa (2.1).
- Report vecchio, task saltato o intera suite ignorata → rifiuto (2.1).
- CLI isolata → nessuna compilazione del server (2.2). Core diretto → retry disponibili senza motore di coda (2.4).
- Modulo selezionato con errore o target senza test → nessun artefatto (2.2).
- Riferimento CLI fissato verde e main divergente → segnalazione separata (2.3).

---

### Task 2.1 · Impedire risultati parziali in Gradle

**Files**

- Java — modificare `platform/core/scheduler/build.gradle`, `gradle/module-contracts.gradle`, `scripts/verify-java-selection.py`, `docs/testing.md`.

**Interfaces**

- Ingresso — Task `:scheduler:test`, `verifyRecipeModules`, `assembleRecipeCli`, progetti ufficiali delle due code.
- Uscita — Una sola lista delle classi obbligatorie nella proprietà Gradle `schedulerRequiredSuites` del progetto scheduler. Eventi `afterTest` raccolti per nome qualificato della classe esterna.

- [ ] Scrivere la regressione con queste asserzioni.

```python
# verify_scheduler_failures, dopo un assembly riuscito
assert filtered.returncode != 0 and ":scheduler:test" in filtered_output
assert skipped.returncode != 0 and ":scheduler:test" in skipped_output
assert cli_only.returncode == 0
assert not (required_suites - passed_suites)  # esecuzione completa
```

- [ ] Eseguire prima della modifica. Oggi il primo comando passa con 16 casi. Far fallire la regressione Python richiedendo il rifiuto anche dopo un assembly riuscito.

```sh
./gradlew -Precipe=recipes/cli-admin.yaml :scheduler:test --tests '*PendingWorkStoreTest' verifyRecipeModules
python3 scripts/verify-java-selection.py queues --max-workers=3 --console=plain
```

- [ ] Derivare le suite dai file `*Test.java` inclusi nel source set di test, con package verificato. Mantenere esplicitamente obbligatori `PendingWorkStoreTest`, `SchedulerArchitectureTest` e, solo con entrambe le code interne, `SchedulerConformanceTest`, `SchedulerModelTest`, `SchedulerSwitchRaceTest`. Usare la stessa condizione per compilazione e verifica.
- [ ] Rifiutare i filtri di metodo, classe o file sul task quando è richiesta la verifica server, distinguendoli dalle esclusioni del source set. Confrontare i successi per classe, elencare le assenti. Mantenere la protezione da cache, NO-SOURCE e `-x`.
- [ ] Aggiungere alla fixture i casi `--tests`, esclusione di una classe, tutti ignorati, assenza del file obbligatorio e CLI isolata. Eseguire anche `core`, `async-only`, `sync-only`, `fork` con lo stesso script.
- [ ] Ripetere la prova. Il primo comando deve fallire per il filtro. Gli script devono passare. Il solo `:scheduler:test --tests "*PendingWorkStoreTest"` resta consentito.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Reject partial scheduler evidence in server recipes`.

### Task 2.2 · Unificare i percorsi Rust di verifica

**Files**

- Rust — modificare `xtask/src/{main,verify,lib,bundle}.rs`, `xtask/tests/{cli,recipe_bundle}.rs`, `scripts/test-recipe-isolation.py`, `README.md` e `docs/architecture/selected-modules.md`.

**Interfaces**

- Ingresso — `Selection`, `Profile`, `verify::run` e M1. Il plugin esistente invoca `xtask build --verify` per il server.
- Uscita — `verify::run_for(root: &Path, selection: &Selection, scope: Scope) -> Result<(), String>` con `Scope::{Distribution,Cli}`. La verifica distribuzione include i contributi CLI come oggi.

- [ ] Scrivere la regressione con queste asserzioni.

```rust
// yaml_rejects_broken_selected_module
assert!(!result.status.success());
assert!(stderr(&result).contains("selected failure"));
assert!(!output.exists());
// empty_scheduler_suite_is_rejected
assert!(!has_passed_cases("test result: ok. 0 passed; 1 ignored"));
// cli_without_server
assert!(cli.status.success());
assert!(!cli_output.join("nanofaas-control-plane").exists());
```

- [ ] Eseguire prima della modifica. Il percorso YAML oggi rifiuta il flag `--verify` e senza flag non osserva il fallimento del test selezionato. Usare fixture isolate, con mutazioni registrate nei soli clone di prova.

```sh
cargo test --locked -p xtask --test cli --test recipe_bundle
cargo test --locked -p xtask --lib verify::
python3 scripts/test-recipe-isolation.py
```

- [ ] Portare `recipe assemble` alla verifica completa predefinita e accettare `--verify` esplicito. Tenere `build` senza flag per compilazioni rapide. Mantenere `build --verify` anche per il plugin. Per `recipe cli` eseguire il profilo CLI con contratti API e test CLI dei soli moduli selezionati. Vietare i flag duplicati e quelli estranei a validate/convert.
- [ ] Anticipare il controllo della destinazione e della pulizia prima delle suite costose. Conservare la stessa `Selection` e confrontare stato Git e sorgenti a cavallo di verifica e build. Fallire prima della pubblicazione se cambiano.
- [ ] Estrarre `fn has_passed_cases(log: &str) -> bool` dal controllo dei test di modulo e riutilizzarlo per entrambi i target `pending_work` e `pending_work_root_review` quando è selezionata una coda interna o esterna. Mantenere le prove del control plane con le feature dovute e i test specifici dei provider. Provare fixture senza fonti non selezionate e con descrittore escluso malformato.
- [ ] Riportare nei log esito, revisione, identità, profilo, target e casi passati o ignorati. Legare il riepilogo al digest prodotto, distinguere build rapida e verificata. Non cambiare lo schema dei manifest letti dal plugin.
- [ ] Ripetere la prova. Fallimenti, zero casi e modifiche concorrenti sono intercettati per entrambe le vie. Le ricette valide passano, compresa `recipes/external-queue.yaml`. Verificare dai comandi Cargo che la sola CLI non compili il control plane.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Verify the resolved Rust recipe before distribution`.

### Task 2.3 · Sorvegliare il contratto CLI nel tempo

**Files**

- Rust — modificare `scripts/verify-cli-api.py`, `.github/workflows/ci.yml`, `docs/testing/cli-recipes.md`. Creare `scripts/test_cli_reference.py`.

**Interfaces**

- Ingresso — Riferimento Java fissato `848c842156e41e2ac1263815e39059600245a526`, tre ricette CLI e confronto delle operazioni OpenAPI.
- Uscita — `verify_reference(actual: str, expected: str) -> None` e opzione `--expected-java-sha` con valore predefinito `JAVA_COMMIT`.

- [ ] Scrivere la regressione con queste asserzioni.

```python
# test_reference_mismatch_and_explicit_sha
with self.assertRaises(RuntimeError):
    verify_reference("a" * 40, "b" * 40)
self.assertIsNone(verify_reference("b" * 40, "b" * 40))
self.assertNotEqual(java_routes, rust_routes)  # fixture con una rotta rimossa
```

- [ ] Eseguire prima della modifica. Oggi il confronto rifiuta una revisione nuova anche se esplicitamente richiesta.

```sh
python3 -m unittest discover -s scripts -p 'test_cli_reference.py'
```

- [ ] Mantenere fisso lo SHA nella CI delle PR. Aggiungere un controllo manuale e settimanale isolato che risolva main Java una volta, ne registri lo SHA e lo passi al confronto. Usare permessi di sola lettura e nessun segreto di pubblicazione.
- [ ] Riutilizzare le tre build CLI e le sonde esistenti. Distinguere riferimenti incompatibili, rotte mancanti e comportamento CLI diverso. Una fixture con rotta rimossa deve far fallire la sonda reale. Nel test caricare il file con `importlib.util.spec_from_file_location` per via dei trattini nel nome.
- [ ] Ripetere la prova. Suite verde, mismatch intenzionale segnalato. Il job periodico non deve duplicare la matrice delle ricette sui push.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Check CLI compatibility against pinned and current Java revisions`.

### Task 2.4 · Proposta · togliere il motore dal server Java senza strategie

**Files**

- Java — modificare `platform/control-plane/build.gradle`, `gradle/module-contracts.gradle`, `scripts/verify-java-selection.py`, `docs/architecture/module-boundaries-and-layout.md`.
- Nel control plane, package `it.unimib.datai.nanofaas.controlplane.service`, isolare `SchedulerConfiguration`, `EngineInvocationEnqueuer`, `EngineSyncQueueGateway`, `EngineWorkloadMetricsSource`, `SchedulerLifecycleAdapter` e la riga corrispondente in `src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.
- Verificare `SchedulerCompositionTest`, `CoreOnlyApiTest`, `ExecutorBackedInvocationEnqueuerTest`, `InvocationServiceCoreRetryTest`, `CoreArchitectureTest` e `ModuleBoundaryArchitectureTest`.

**Interfaces**

- Ingresso — Oggi `SchedulerConfiguration` richiede un bean `SchedulingStrategy`. Il profilo diretto ha `NoOpInvocationEnqueuer` per l’ammissione e `ExecutorBackedInvocationEnqueuer` per i retry. `-PcontrolPlaneModules=none :control-plane:bootJar` include comunque `BOOT-INF/lib/scheduler-0.24.0.jar`.
- Uscita — Un’unica decisione di composizione `requiresQueueEngine` governa dipendenza di produzione, adattatori, autoconfigurazione e obbligo della suite in 2.1. La presenza di codice strategia nella distribuzione è distinta dalla sua attivazione a runtime.

- [ ] Scrivere la regressione con queste asserzioni.

```python
# check_queue_engine_artifact, zipfile sul bootJar appena costruito
engines = [p for p in entries if p.startswith("BOOT-INF/lib/scheduler-") and p.endswith(".jar")]
assert len(engines) == int(requires_queue_engine)
assert any(p.endswith("/SchedulerConfiguration.class") for p in entries) == requires_queue_engine
assert any(p.endswith("/ExecutorBackedInvocationEnqueuer.class") for p in entries)
```

- [ ] Eseguire prima della modifica. Oggi compaiono tutte e tre le voci. Il test di composizione verifica correttamente l’assenza dei bean del motore. Non prova l’assenza del JAR.

```sh
./gradlew -PcontrolPlaneModules=none :control-plane:bootJar
jar tf platform/control-plane/build/libs/app.jar | grep -E 'BOOT-INF/lib/scheduler-|/SchedulerConfiguration.class|/ExecutorBackedInvocationEnqueuer.class'
./gradlew -PcontrolPlaneModules=none :control-plane:test --tests '*CoreOnlyApiTest' --tests '*InvocationServiceCoreRetryTest' --tests '*ExecutorBackedInvocationEnqueuerTest' --tests '*SchedulerCompositionTest'
```

- [ ] Trattare questa ottimizzazione come scelta da approvare. Definire nel progetto Java una dichiarazione di capacità delle strategie per i moduli selezionati, consultabile in configurazione senza ispezionare i moduli omessi. Proposta compatibile con 0.1.7 per le due code ufficiali e per i moduli esterni dotati di un file `scheduler.properties` con `providesStrategy=true` o `false`. Per sorgenti esterne precedenti prive della dichiarazione preservare il motore finché la capacità non è nota. Evitare proprietà sconosciute in `module.properties`. Se si preferisce un attributo nel descrittore occorre prima aggiornare il plugin.
- [ ] Condizionare la dipendenza di produzione e l’inclusione dei cinque adattatori e del relativo import Spring in jar, bootRun e AOT. Mantenere invariati `:execution-runtime-api`, `SchedulerExecutors`, timer di backoff, cancellazione e shutdown. Preservare i test unitari del motore con dipendenze di solo test. Se il classpath JUnit è più ampio del prodotto, ispezionare e avviare separatamente il JAR reale senza scheduler.
- [ ] Aggiornare 2.1 e la matrice. Spostare i casi negativi di esclusione dello scheduler da `core` a `queues`. Nel core richiedere le prove di invocazione diretta e retry. Rimuovere il marcatore di presenza incondizionato dal test architetturale e mantenere il controllo per i profili con code. Verificare che un cambio di profilo senza clean non lasci classi o import residui.
- [ ] Provare nessun modulo, soli moduli privi di strategia, coda singola, entrambe, strategia esterna e modulo esterno legacy. Distinguere il profilo senza code da quello che include una strategia e la disattiva a runtime. Nel primo verificare `:invoke`, `:enqueue` con 501, retry fino al limite configurato e nessun worker di coda. Nel secondo mantenere il motore compilato. Ripetere per immagine native su Linux.
- [ ] Ripetere la prova. Con `none` rimane solo la voce per il retry. Le strategie selezionate hanno un solo motore e i relativi test di ricetta. Riportare la dimensione prima e dopo senza dedurre guadagni di latenza.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Exclude the queue engine from direct Java distributions`.
