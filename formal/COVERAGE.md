# Formal implementation coverage

The framework inventory has 23 active proofs with implementation comparisons. Each row describes the
observed projection. Other behaviors in a module's rationale remain outside that evidence. Lean checks
integer lists against recorded implementation outputs. TLC checks a bounded model and the recorded path.

| Target | TLC projection | Lean comparison |
| --- | --- | --- |
| reaktor-state | Compiled choice to a final state | All nine cells of the three-state choice mask |
| reaktor-v3 | Root commitment activation and release | Lease ownership for root and child commitments |
| reaktor-gate | Pending → approved → used | Use admission for every approval state |
| reaktor-rffi | Hello, receive, authenticate, drain, close | Fence admission for all nine phases |
| reaktor-work | Durable cursor crossing its expiry | Six clock samples including the exact deadline |
| reaktor-actor | Restart delay through saturation | Thirteen default backoffs before jitter |
| reaktor-struct | Native writer and committed word pair | Wire signature, version, header size and alignment |
| CheckFlight | Start and lapse | Lapse destination from every state |
| reaktor-ffi | Native pins, ring tail and stream credit debits | Twelve packed frame words |
| reaktor-graph-runtime | One provider's compiled phase sequence | Pending scope and port resolution laws |
| session-slot | Preview publication and close | Tier B, TLC only |
| reaktor-hitl | Resolution, expiry and binding supersession | Tier B, TLC only |

The state and flight tests exercise transition tables independently. The workspace inventory also checks
the consumer machine and test source digests. Standalone source exports check the recorded flight path
against the shared state engine. The fiber trace projects phase only. Installation and retirement are
model inputs. The slot trace covers synchronous preview. Neither trace exercises concurrent teardown.
The native tests do not establish memory ordering or network liveness. The original TLC configurations
retain their liveness properties during model checking. Finite replay checks safety and reachability.

## Planned obligations

These entries have implementation anchors and no registered proof yet. They receive no passing verdict.

| Target | Tier | Remaining comparison |
| --- | --- | --- |
| reaktor-service | A | Unknown outcomes, retries and interceptor ordering |
| reaktor-graph-port | A | Compatibility, cardinality and composition |
| reaktor-work-graph | A | Plan ordering and lease fencing |
| reaktor-auth-core | A | Tuple evaluation, cycles, revocation and labels |
| reaktor-security | A | Epoch races, rollback and native envelope bounds |
| reaktor-ksp | B | Layout offsets and emitter alignment |
| reaktor-compiler-plugin | B | Record eligibility and Str16 lowering |
| reaktor-db | B | Conditional journal replay, invalidation and policy |
| reaktor-cluster | B | Capacity leases and host recovery |
| reaktor-code | B | UTF-16 splice bounds and path confinement |
| reaktor-conductor | B | Checkpoint idempotency and budget enforcement |
