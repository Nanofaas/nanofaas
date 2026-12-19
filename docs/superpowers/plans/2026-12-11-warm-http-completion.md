# Completamento HTTP delle invocazioni warm

**Obiettivo.** Per tutti e sei gli SDK, il risultato di `POST /invoke` viaggia una sola volta nella risposta HTTP. Il watchdog one-shot continua a consegnare il risultato via callback. Questo estende la [issue #371](https://github.com/Nanofaas/nanofaas-control-plane-java/issues/371), nata dalla differenza fra Java Spring e Java Lite sul JSON malformato.

**Ambito.** Java Spring, Java Lite, Go, JavaScript, Python e Rust, chiamati direttamente oppure dal control plane. I percorsi sotto si riferiscono al checkout con i provider in `platform/modules/deployment-provider/`. Su un ramo precedente seguire i file equivalenti. Per l’esecuzione del piano usare `superpowers:executing-plans` e verificare ogni gruppo di modifiche prima di procedere.

## Contratto osservabile

| Caso | Esito richiesto |
|---|---|
| Warm, esecuzione conclusa | La risposta HTTP trasporta il risultato, inclusi status applicativo, header consentiti ed encoding. Zero POST di completamento anche con `CALLBACK_URL`, `X-Callback-Url` o entrambi impostati. |
| Warm, corpo JSON sintatticamente malformato | HTTP 400, JSON con `error.code = "INVALID_JSON"` e `error.message` testuale non vuoto. Zero avvii dell’handler, zero callback, anche con ID valido. Il testo diagnostico può variare con il parser. |
| Warm, risposta persa, scadenza o saturazione | Il control plane applica la politica di errore e retry al risultato del dispatch HTTP. Restano distinti timeout del chiamante, timeout del tentativo e fine fisica del lavoro. |
| Watchdog one-shot | Con `WARM` disabilitato, `CALLBACK_URL` ed `EXECUTION_ID` identificano la destinazione e l’esecuzione. Il watchdog continua a inviare il risultato e a gestire gli errori di consegna. L’endpoint `POST /v1/internal/executions/{executionId}:complete` resta disponibile anche durante gli aggiornamenti misti. |

## 1. Fissare il contratto condiviso

- [x] In `sdks/runtime-contract/` aggiornare insieme `failure-wire-corpus.json`, `saturation-wire-corpus.json`, il validatore, i relativi test e il README. Versionare i formati modificati e aggiornare i lettori. Rimuovere `malformedCallbackRuntimes` e le aspettative di saturazione, retry e consegna callback dei runtime warm. Conservare limiti e casi indipendenti di ingresso, uscita, handler, deadline e arresto.
- [x] Far consumare ai sei adattatori gli stessi casi: successo, errore handler, timeout, output troppo grande e il corpo di un byte `{`. Per quest’ultimo provare ID presente e assente. Eseguire contro un ricevitore HTTP locale con combinazioni di header e ambiente, inclusa l’assenza di entrambi. Asserire lo status e il corpo, il conteggio degli avvii e **zero richieste al ricevitore** dopo il drenaggio del runtime. Aggiungere una richiesta valida dopo l’errore per verificare il rilascio delle risorse.
- [x] Eseguire i nuovi casi sui runtime correnti e registrare quali violano il contratto. Validare il corpus con `uv run --python 3.12 --with pytest --with jsonschema --with pyyaml python -m pytest sdks/runtime-contract`. Pubblicare corpus e adattatori insieme alle modifiche SDK del punto 2 affinché la CI resti verde.

## 2. Uniformare i sei runtime HTTP

- [x] Modificare i percorsi reali di invoke: `InvokeController.java` e la gestione degli errori di parsing in `sdks/java/`, `InvokeHandler.java` in `sdks/java-lite/`, `sdks/go/nanofaas/http_invoke.go`, `sdks/javascript/src/runtime.ts`, `sdks/python/src/nanofaas/runtime/app.py` e `sdks/rust/src/invoke.rs`. Gestire il 400 al livello che intercetta un errore sintattico, anche quando il framework lo genera prima dell’handler. Mantenere separati JSON malformato, corpo troppo grande e lettura scaduta.
- [x] Rimuovere dal percorso warm selezione della destinazione, prenotazioni di capacità per callback, serializzazione duplicata, client di consegna, retry, worker e metriche esclusivamente callback. Tracciare gli usi condivisi prima di rimuovere tipi pubblici o impostazioni. Conservare limiti HTTP di output, contabilità del lavoro ancora attivo, health, tracing e identità del tentativo. Una destinazione legacy irraggiungibile deve permettere comunque una normale risposta HTTP.
- [x] Verificare anche la risposta applicativa marcata con `X-NanoFaaS-Function-Status`, compreso uno status applicativo 4xx con header e body, e l’errore di piattaforma senza marker. Eseguire le suite: `./gradlew :sdks:java:test :sdks:java-lite:test`; nelle rispettive directory SDK, `go test ./...`, `npm ci && npm test`, `uv run --python 3.12 --extra test --with-editable . python -m pytest tests/` e `cargo test`.

## 3. Semplificare provider e control plane

- [x] Eliminare l’iniezione di `CALLBACK_URL` dai pod e container warm in `KubernetesDeploymentBuilder.java` e `LocalManagedDeploymentProvider.java`. Aggiornare le proprietà di Kubernetes, container e containerd, `LocalDeploymentSettings.java`, `application.yml`, i valori e il template Helm, e i due stack Compose. Verificare i manifest generati e l’ambiente finale dei tre provider, anche in presenza di una vecchia configurazione o di un override nel manifest funzione.
- [x] In `ExternalDispatcher.java`, `AttemptCoordinator.java` e nei test del servizio verificare che la risposta HTTP da sola chiuda il tentativo e pubblichi l’esito sia per invocazione sincrona sia per invocazione accodata con polling. Coprire output marcato, errore di piattaforma, risposta persa dopo l’avvio e risposta tardiva dopo un retry. Asserire un solo esito terminale, ID stabile, numero di tentativo crescente e rispetto del limite retry configurato. Documentare la mappatura HTTP già prevista per gli errori upstream. Il 400 diretto dell’SDK è un contratto distinto dalla risposta del gateway.
- [x] Conservare in `InvocationController.java` la rotta di completamento per watchdog e immagini precedenti e in `AttemptCompletion.java` le protezioni per duplicati e tentativi obsoleti. Affiancare al test di compatibilità `MarkedResponseCallbackOrderTest.java` un test warm che conclude l’esecuzione senza chiamare la rotta. Eseguire `./gradlew test -PcontrolPlaneModules=all` e renderizzare `helm template nanofaas deploy/helm/nanofaas`. I test dei provider devono ispezionare l’ambiente della funzione, oltre al Deployment del control plane.

## 4. Proteggere il one-shot e documentare il passaggio

- [x] Usare `runtimes/watchdog/src/main.rs` e `runtimes/watchdog/tests/integration/` per verificare HTTP, stdio e file: il ricevitore ottiene il risultato per l’ID atteso, il fallimento di consegna segue i retry previsti e l’assenza della destinazione impedisce l’avvio one-shot. Confrontare con il watchdog warm che risponde su HTTP. Eseguire `cargo test --manifest-path runtimes/watchdog/Cargo.toml` e la suite `runtimes/watchdog/test.sh` nell’ambiente container supportato.
- [x] Aggiornare `docs/control-plane.md`, `runtimes/watchdog/README.md`, il contratto SDK e le istruzioni di migrazione. Precisare che chi consumava callback da un SDK warm deve leggere la risposta di invoke, quali impostazioni e metriche perdono effetto, e come il retry può ripetere lavoro già eseguito se la risposta si perde.
- [ ] Verificare in staging entrambe le combinazioni di versione: control plane aggiornato con immagine warm precedente e SDK aggiornato con control plane precedente. Nel primo caso verificare la configurazione effettiva dei pod già avviati e dopo il redeploy. Nel secondo verificare il completamento anche se viene ancora iniettato il vecchio URL. Chiudere la issue dopo aver riportato risultati dei sei SDK, dei tre provider e del watchdog.
