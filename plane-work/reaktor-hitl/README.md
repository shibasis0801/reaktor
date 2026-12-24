# reaktor-hitl

Reusable human-in-the-loop (HITL) coordination runtime for Reaktor workflows and interactive portal flows.

- `model/`: `Challenge`, `ChallengeKind`, `TakeoverReason`, `ChallengeLifecycle` (`reaktor-state`), `OtpChannel`, `OtpCandidate`, and `EphemeralCode`.
- `otp/`: `OtpMatcher` for extracting OTP candidates from user-authorized notification streams (`reaktor-notification-listener`) so a human can verify and relay a code in one tap.
- `api/`, `store/`, `service/`: `ChallengeService` (`reaktor.hitl`), `ChallengeStore` over `ObjectDatabase`, and `ChallengeServer` with revision-fenced writes, push dispatch, and workflow wake callbacks.

Hosts bind authenticated callers to `Operator.principal`. Human settlement requires an audience match, and approval and review decisions require an independent human. Pass the revision observed by the caller as `expectedRevision`. Older requests use the revision the server reads for the current attempt.

`list()` reads the stored state. Hosts call `expireDue(now)` on their timer and can collect `watch()` for the current feed and subsequent changes, or `watchFrom(request, resumeAfter)`, whose pages carry the `WatchCursor` they are current through: a watcher reconnecting with its last cursor resumes without a redundant snapshot, and a cursor from another host lifetime starts from a fresh one.

`expireDue(now)` reads only the due range of the `ChallengeDue` index, one entry per open challenge keyed by its next instant: expiry, a lapsed claim lease, or the end of a deferral. A claim holds a lease from its producer's policy; claiming again renews it, another operator is refused while it is live, and the timer hands a lapsed claim back to the queue and pushes it again. `defer` releases any claim and keeps the challenge out of feeds listed with `includeDeferred = false` until the deferral ends, within the producer's deferral count and window. Every command takes an optional `commandKey`: a keyed open always names the same challenge for its requester, and a keyed move is stamped into the challenge by the same revision-fenced write, so a retry reads the first result and another move reusing the key is refused.

`ChallengeProducers.Standard` registers the twenty producers with their kind, lease and deferral policy, and `coverage()` derives the producer-by-capability matrix from those policies. The first `expireDue` of each host runs `reconcile(now)`, which indexes open challenges the due index misses and records settlements the wake ledger misses. When a producer changes a binding, it calls `supersedeBinding(source)` or opens the replacement through the same authenticated requester. Both expiry and supersession wake the workflow after the terminal write.

Every terminal write records its own revision as `settledRevision` and issues one `SettlementReceipt` — approval, refusal, cancellation, expiry or replacement — to `WorkflowSignalSink`. The `ChallengeWakes` ledger claims each receipt by conditional write before delivery, so hosts sharing a database deliver it once. A wake that throws stays pending, a claim its host never acknowledged lapses after a minute, and `expireDue(now)` delivers both, together with a terminal write whose ledger entry never landed. Settlements recorded before receipts existed are never replayed. A workflow resumes once per `SettlementReceipt.id`. A caller that lost the reply to its own resolve, decline, cancel or relay retries with the same `expectedRevision` and reads the settlement it made instead of a conflict.

CAPTCHAs, hardware signature tokens, and sensitive confirmations are modeled as explicit visible `HumanTakeover` steps completed directly by the human operator — never automated or bypassed.
