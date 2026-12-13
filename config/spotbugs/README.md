# SpotBugs baseline

`exclude.xml` documents narrowly scoped false positives. `baseline.xml` freezes
222 unique findings (228 when frozen at NanoFaaS `ef856960` with SpotBugs 4.10.4; the Kubernetes provider and `FunctionService` constructor findings, the execution lookup's monitor finding and `ExecutionStore`'s two constructor-throw findings moved to `exclude.xml`, and `WaitEstimator`'s constructor finding was fixed by making the class final). It is debt, not a
claim that these findings are safe. Exact instance hashes ensure a new finding
is not admitted merely because its bug type or package already exists.

Follow-up: issue #238. Review nullability and concurrency findings first, then
exposed representation and constructor warnings. For each removal, reproduce
the finding, fix or explain it, and run `releaseChecks` before removing its hash.
Do not regenerate the baseline on each build. If a finding changes, review its
new report; do not refresh hashes merely to obtain a green gate.

The baseline retains class/method/field identifiers for review. The full-composition inventory includes two containerd findings from unchanged
source after the pinned dependency bootstrap.

The live `MeterRegistry`, `P2pSettings` and `PeerTable` collaborators introduced by node-information exchange are intentionally shared. Their constructor-field `EI_EXPOSE_REP2` matches are narrowly excluded in `exclude.xml`; this does not baseline or suppress synchronization findings. Polling acquires its messaging transport under the instance monitor and retains it for deferred subscriptions in that round.

The managed deployment adapter and dispatcher registry are also injected live
collaborators. Their constructor-field exclusions preserve that shared identity.
Reservation dispatch/close deliberately use the same pool monitor as admission
and membership changes; only those two monitor warnings are excluded. The timeout
is captured under that monitor, and readiness exposes a cancellable copy without exposing the owned future.

The control-plane split changes four exact constructor identities. The registry
still loads the catalog at construction through FunctionCatalogStorage. The
completion handler and reactive coordinator still retain the injected Metrics
instance after switching retry, admission and routing contracts. The sync queue
controller still retains the supplied WaitEstimator in its new package. These
four existing findings remain tracked with their new signatures and unchanged
priorities. No matching rule was widened.
