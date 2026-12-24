# Challenge lifecycle proof boundary

- **Scope.** TLC explores an approval or review challenge with a requester, an independent audience member, an outsider, and an agent. It checks independent human settlement, one terminal commit, a deadline for expiry, and supersession on a changed digest. Failed attempts leave the modeled state unchanged.
- **Bond 1.** `ChallengeTraceTest` writes runtime projections under `build/formal-traces/` after `:reaktor-hitl:jvmTest`. Run `formal/check.py --replay <trace.jsonl>` for each emitted file from the Reaktor root.
- **Bond 2.** Tier B is single-sided and has no Lean proof.
- **Assumed.** The host authenticates kinds and roles, calls `expireDue` on its timer, and supplies the current producer binding. The model bounds one challenge and one binding identity. Clock delivery, authentication, persistence, and notification delivery stay outside the model.
- **Dynamic gap.** JVM tests cover stored revisions, competing settlement, audience rejections, read-only listing, live updates, and terminal wake callbacks. Claim leases and deferrals add one non-terminal `release` move (Claimed to Notified) that the model does not include; it never settles a challenge, and tests alone cover it, together with keyed commands, the due index and resumable watches.
