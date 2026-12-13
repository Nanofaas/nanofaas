# M4 · Misure di attesa nelle code Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Ottenere misure comparabili e riconoscere esplicitamente le osservazioni mancanti.

**Architecture:** Usare la stessa categoria Java attuale su entrambi i nuovi runtime. Registrare il tempo di inserimento effettivo sotto lock ed emettere fuori dal lock. NanoLab sceglie il profilo di osservazione e invalida le calibrazioni incompatibili.

**Tech Stack:** Java 25, SLF4J, Rust 1.100.1, Tokio, Python 3.12+, uv, NanoLab.

**Spec:** [Audit](../../audits/2026-12-13-nanofaas-audit.md) · [Decisioni trasversali e consegna](2026-12-13-nanofaas-workflows.md)

## Global Constraints

- Categoria corrente `it.unimib.datai.nanofaas.scheduler.QueueObservation`. Storica `it.unimib.datai.nanofaas.execution.QueueObservation`. Predefinito disattivato. Nessun alias da introdurre in Java.
- Chiave `(processId, executionId, attempt)`. Tempi monotoni dello stesso processo. Non sommare tempi tra nodi. Conservare `function` e `originalId` se presente.
- Seguire `docs/architecture/adr-238-engine-boundaries.md` di Java per le modifiche sul percorso critico. Non cambiare precedenze, retry, deadline o ordine della coda. Nessuna affermazione di equivalenza prestazionale prima della calibrazione.

## Review Focus

- Contesa prima della prenotazione → esclusa dalla residenza (4.1).
- Livello globale INFO o WARN → disabilitazione ed esplicita attivazione indipendenti (4.1).
- DISPATCH scritto prima di QUEUED → usare il tempo monotono (4.2).
- Tentativi diversi, eventi doppi o assenti → separazione o campione indisponibile (4.2 e 4.3).
- Categoria storica o nuova calibrazione → nessun riuso silenzioso di dati precedenti (4.3).

---

### Task 4.1 · Allineare l’istante e la configurazione Rust

**Files**

- Rust — `platform/core/scheduler/src/engine.rs`, `platform/core/scheduler/tests/support/scheduler_engine.rs`, `crates/control-plane/src/modules/execution_runtime/queue.rs`.
- Configurazione e test — `crates/control-plane/src/{bootstrap/startup_input.rs,core/config/config.rs,main.rs}`, creare `crates/control-plane/tests/queue_observation.rs`. Aggiornare `docs/testing/java-test-port/scheduler-http-composition.md`.

**Interfaces**

- Ingresso — Motore in `nanofaas-scheduler`, `SchedulingTicket`, `LoggingConfig`, `QueueDispatch`.
- Uscita — Aggiungere al motore `enqueue_observed` con gli stessi parametri di `enqueue`, successo `(SchedulingTicket, Instant)` ed errore immutato. Aggiungere `NANOFAAS_QUEUE_OBSERVATION` e `--nanofaas.queue-observation` booleani con default false.

- [ ] Scrivere la regressione con queste asserzioni.

```rust
// admission_contention_is_not_queue_residence, orologio controllato
assert_eq!(accepted_at, after_contention);
assert_eq!(ticket.enqueued_at, before_contention);
// queue_observation_is_opt_in
assert!(default_queue_events.is_empty());
assert_eq!(enabled_events.len(), 2);
assert_eq!(enabled_events[0]["logger"], "it.unimib.datai.nanofaas.scheduler.QueueObservation");
```

- [ ] Eseguire prima della modifica. Prima della modifica la configurazione base produce eventi a INFO e il timestamp deriva dalla creazione del ticket.

```sh
cargo test --locked -p nanofaas-control-plane --no-default-features --features async-queue,sync-queue --lib admission_contention_is_not_queue_residence
cargo test --locked -p nanofaas-control-plane --no-default-features --features async-queue,sync-queue --test queue_observation
```

- [ ] Sincronizzare produttore e detentore del lock con una barriera nel test. Campionare dopo `state.track` e prima di rilasciare il lock. Usare l’orologio del motore e lo stesso dominio temporale per i due estremi. Condividere il corpo con `enqueue` e mantenere il suo tipo originario. Evitare letture aggiuntive per la telemetria disattivata.
- [ ] Usare il nuovo istante solo per QUEUED. Evitare serializzazione sotto lock e inizializzazione dell’osservatore se disabilitato. Conservare il livello globale e usare una configurazione dedicata per gli eventi abilitati a INFO. Controllare false, true, valore invalido e precedenza CLI su ambiente.
- [ ] Provare richieste reali su loopback con entrambi i livelli globali, un rifiuto senza prenotazione e due tentativi. Verificare che i log ordinari abbiano lo stesso livello di prima.
- [ ] Ripetere la prova. Il test filtrato esegue almeno un caso. JSON con una coppia per tentativo ammesso, nessun evento su rifiuto prima dell’inserimento. Verificare i test di switch e scadenza con M2.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Measure Rust queue residence after admission and make events opt-in`.

### Task 4.2 · Eliminare la dipendenza dall’ordine di consegna in Java

**Files**

- Java — modificare `platform/modules/offload/src/test/java/it/unimib/datai/nanofaas/modules/offload/oneshot/routing/RouletteQueueE2eTest.java` e `docs/testing/one-shot-roulette.md`.

**Interfaces**

- Ingresso — Campioni SLF4J catturati nei tre casi già esistenti, con e senza logging.
- Uscita — Helper di test `static void assertAttempt(List<Map<String,Object>> events)` per una sola chiave, senza modifica al motore Java.

- [ ] Scrivere la regressione con queste asserzioni.

```java
// unorderedDeliveryKeepsMonotonicOrder
assertAttempt(List.of(dispatch20, queued10));
assertThrows(AssertionError.class, () -> assertAttempt(List.of(dispatch20, queued30)));
assertThrows(AssertionError.class, () -> assertAttempt(List.of(queued10, queued10, dispatch20)));
```

- [ ] Eseguire prima della modifica. Estrarre prima l’asserzione esistente senza cambiarla. La coppia invertita artificialmente deve fallire. Il rischio deriva dall’ordine dei thread, senza fallimento spontaneo osservato.

```sh
./gradlew :control-plane-modules:offload:test --tests '*RouletteQueueE2eTest'
```

- [ ] Usare `org.junit.jupiter.api.Assertions.assertThrows` per i due controlli negativi. Su un’istantanea stabile degli eventi raggruppare per chiave, richiedere un evento per tipo e verificare `dispatchNanos >= queuedNanos`. Preservare i tre tentativi previsti, i controlli HTTP, l’isolamento e il caso OFF.
- [ ] Correggere la descrizione di `RETURNED`. Mantenerne la lettura storica in NanoLab senza richiederne l’emissione ai runtime correnti.
- [ ] Ripetere la prova. Casi INFO locale e vicino, OFF e ordine simulato tutti verdi. Resta negativo un intervallo temporalmente impossibile.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Assert queue event timing independently of delivery order`.

### Task 4.3 · Aggiornare avvio, raccolta e calibrazione NanoLab

**Files**

- NanoLab — prefisso `packages/nanolab/src/nanolab/`. Modificare `config/one_shot.py`, `plans/one_shot_common.py`, `tasks/one_shot/{logging,queue_telemetry,calibration}.py`.
- Test in `packages/nanolab/tests/one_shot/{test_resources,test_logging,test_queue_telemetry,test_calibration_pipeline}.py`.

**Interfaces**

- Ingresso — `OneShotLogs`, `queue_timings(events)`, `RecipeDistribution`, eventi di 4.1 e 4.2.
- Uscita — `OneShotLogs.queue_logger` con alias `queueLogger` e valori `scheduler` predefinito ed `execution` storico. Un solo metodo `logger_name() -> str` determina la categoria per avvio e query.

- [ ] Scrivere la regressione con queste asserzioni.

```python
# test_queue_correlation_and_logging_identity
assert current.logger_name() in java_args_text and current.logger_name() in query
assert current.fingerprint() != historical.fingerprint()
assert queue_timings([dispatch20, queued10])[0]["queueWaitSeconds"] == 10 / 1e9
assert queue_timings([queued10, queued10, dispatch20])[0]["queueWaitSeconds"] is None
assert len(queue_timings([queued10, retry_queued])) == 2
```

- [ ] Eseguire prima della modifica. La categoria precedente è fissata in avvio e query. Aggiungere fixture con `attributes`, chiavi distinte, confini mancanti, doppioni e cambio di processo.

```sh
uv run --package nanolab pytest packages/nanolab/tests/one_shot/{test_resources,test_logging,test_queue_telemetry,test_calibration_pipeline}.py
```

- [ ] Usare la stessa categoria per il flag Spring e la query Loki del singolo nodo. Per un runtime Rust identificato dai metadati passare il flag nativo di 4.1, mai opzioni Spring di logging. Non dedurre il runtime dal nome dell’immagine. Rifiutare combinazioni sconosciute prima del lancio.
- [ ] Preservare la lettura delle registrazioni storiche. Eventi non accoppiabili o intervalli ambigui producono `measurementComplete=false` e `queueWaitSeconds=None`. Una raccolta senza eventi con lavoro accodato deve segnalare dati mancanti.
- [ ] Includere categoria e semantica temporale nella fingerprint quando i log sono attivi. Verificare che log disattivati conservino la compatibilità. Registrare le revisioni e richiedere una nuova calibrazione per le serie confrontabili.
- [ ] Ripetere la prova. Con campioni dei due runtime le misure concordano sullo stesso intervallo sintetico. Provare avvio e raccolta in un ambiente NanoLab già predisposto prima di qualificare misure reali. Se assente registrare la qualifica come aperta.
- [ ] Dopo i controlli dell’indice, creare il commit locale `Align NanoLab queue collection and calibration identity`.
