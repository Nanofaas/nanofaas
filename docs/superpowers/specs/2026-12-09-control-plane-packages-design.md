# Confini dei package del control plane Java e Rust

## Obiettivo

Raggruppare tipi, regole e test in componenti con un’interfaccia piccola. Il
refactoring Java fissa i confini di riferimento. Il porting Rust usa la stessa
separazione dove il contratto è comune e conserva i meccanismi Rust che hanno
già un proprietario e prove dedicate.

## Scelta dei confini

- I package Java con dettagli package-private e i moduli Rust con dettagli
  privati sono adatti a input, formato del catalogo e buffer di consegna.
  Consentono di limitare gli accessi mantenendo i punti d’ingresso esistenti.
- Un package Cargo con una libreria privata è adatto al protocollo wire
  ScaleCube. Il control plane dipende dal codec, che non ha bisogno del control
  plane. In Java il motore ScaleCube è già una libreria esterna e basta
  isolare l’adattatore dentro il modulo `p2p-discovery`.
- Rimandare nuovi progetti Gradle o crate per solver, client CLI e compositore
  OpenAPI fino a un secondo utilizzatore concreto. Il solver Java ha già il
  package `oneshot.solver`. Una SPI generale del control plane è un lavoro
  distinto, anche se può consumare i confini introdotti qui.

## Contratti e proprietà dello stato

| Componente | Dati e operazioni esposte | Proprietario |
| --- | --- | --- |
| Input | Payload grezzo, forma JSON, limiti, risultato di binding o validazione | L’API mantiene precedenza degli errori, rate limit e idempotenza. Il runtime mantiene budget, permessi, timeout e dispatch. Java mantiene l’estimatore in `execution-runtime`. |
| Catalogo | Codec dello snapshot con schema, ordinamento, default e validazione | Storage e coordinatore mantengono lettura, permessi, pubblicazione atomica e risultato del commit. Registry e provider mantengono restore, adozione e pubblicazione. |
| ScaleCube | Frame limitati e messaggi tipizzati di sync, gossip, metadata e failure detector | Il prodotto mantiene socket, membership, selezione, sottoscrizioni, request, send e broadcast. I qualificatori applicativi NanoFaaS appartengono all’adattatore. |
| Buffer delle risposte Rust | Chiavi per vista terminale, cache debole e buffer condivisi | `AppState` possiede l’unica cache. I byte delle consegne possiedono il buffer. L’API sceglie la vista e il runtime possiede i permessi. In Java Spring serializza il `ResponseEntity`, quindi qui il lavoro equivalente riguarda solo Rust. |

La baseline Java per pianificare è `728e5100`. Le fixture Rust esistenti restano
legate alla revisione con cui sono state prodotte. Per validare il nuovo codice
Java si aggiunge il commit esatto dei singoli refactoring e si eseguono i due
riferimenti in locale. Gli SDK, i formati persistiti, le API, ScaleCube 2.7.12,
i limiti, le policy di sicurezza e il ciclo di vita dei componenti fanno parte
del contratto. Le altre correzioni arrivate con il pull e la richiesta Holt
[#365](https://github.com/Nanofaas/nanofaas-control-plane-java/issues/365) hanno tracciamento distinto.

La consegna usa incrementi separati e testabili. Java precede il corrispondente
refactoring Rust per ciascun confine. Le prove sono locali con JDK 25 e Rust
1.100.1, suite core e composizioni mirate. Per Rust si confrontano grafo core,
dimensione release e RSS prima e dopo con lo stesso scenario. I report di
architettura dichiarano quali file, feature, test e macro sono analizzati.
