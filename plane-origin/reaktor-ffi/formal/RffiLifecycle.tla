--------------------------- MODULE RffiLifecycle ---------------------------
(*
 * Formal TLA+ specification of reaktor-ffi Tier-1 Generational Runtime Slot
 * and Close-Drain Barrier (RffiRegistry.cpp: RuntimeSlot::gen_state).
 *
 * Models generational safety and retry after the close deadline:
 *   gen_state packs (generation, closing, active) into one 64-bit atomic word.
 *   Callers acquire with a CAS on a matching generation whose closing bit is clear.
 *   Close fences admission. Only the final close with zero pins releases the slot.
 *   A timed-out attempt leaves the slot fenced and allocated for retry.
 *)
EXTENDS Naturals, FiniteSets

CONSTANTS
    Callers,       \* Set of concurrent caller threads (e.g. {"c1", "c2"})
    MaxGen         \* Bound on slot generation counter for finite state space

VARIABLES
    inUse,         \* BOOLEAN: slot currently allocated to a live runtime
    gen,           \* 0..MaxGen: current generational epoch of the slot
    closing,       \* BOOLEAN: kClosingBit64 set by close()
    active,        \* Nat: count of in-flight callers holding slot reference
    freedGen,      \* SUBSET (0..MaxGen): set of generations already closed & freed
    callerState,   \* [Callers -> {"idle", "acquired", "in_handler", "closing_wait"}]
    callerHandle   \* [Callers -> 0..MaxGen]: generation captured in caller's handle

vars == <<inUse, gen, closing, active, freedGen, callerState, callerHandle>>

Init ==
    /\ inUse = TRUE
    /\ gen = 1
    /\ closing = FALSE
    /\ active = 0
    /\ freedGen = {}
    /\ callerState = [c \in Callers |-> "idle"]
    /\ callerHandle = [c \in Callers |-> 1]

\* Caller snapshots the current live handle (or holds an older stale handle)
CaptureHandle(c) ==
    /\ callerState[c] = "idle"
    /\ inUse = TRUE
    /\ callerHandle' = [callerHandle EXCEPT ![c] = gen]
    /\ UNCHANGED <<inUse, gen, closing, active, freedGen, callerState>>

\* Atomic acquisition requires a matching generation and a clear closing bit
TryAcquire(c) ==
    /\ callerState[c] = "idle"
    /\ LET ok == (gen = callerHandle[c]) /\ (~closing) /\ inUse
       IN IF ok
          THEN /\ active' = active + 1
               /\ callerState' = [callerState EXCEPT ![c] = "in_handler"]
               /\ UNCHANGED <<inUse, gen, closing, freedGen, callerHandle>>
          ELSE \* Rejected cleanly (RFFI_ERR_CLOSED) without pinning
               UNCHANGED vars

\* Caller finishes executing native handler and decrements active count
ReleaseHandler(c) ==
    /\ callerState[c] = "in_handler"
    /\ active > 0
    /\ active' = active - 1
    /\ callerState' = [callerState EXCEPT ![c] = "idle"]
    /\ UNCHANGED <<inUse, gen, closing, freedGen, callerHandle>>

\* A serialized close attempt fences a matching generation, including retries
BeginClose(c) ==
    /\ callerState[c] = "idle"
    /\ inUse = TRUE
    /\ ~\E other \in Callers : callerState[other] = "closing_wait"
    /\ callerHandle[c] = gen
    /\ closing' = TRUE
    /\ callerState' = [callerState EXCEPT ![c] = "closing_wait"]
    /\ UNCHANGED <<inUse, gen, active, freedGen, callerHandle>>

\* The wall-clock deadline is covered by the C++ regression test.
TimeoutClose(c) ==
    /\ callerState[c] = "closing_wait"
    /\ active > 0
    /\ callerState' = [callerState EXCEPT ![c] = "idle"]
    /\ UNCHANGED <<inUse, gen, closing, active, freedGen, callerHandle>>

\* Once the pins drain, close frees the slot and bumps its generation
FinishClose(c) ==
    /\ callerState[c] = "closing_wait"
    /\ closing = TRUE
    /\ active = 0
    /\ freedGen' = freedGen \union {gen}
    /\ inUse' = FALSE
    /\ gen' = IF gen < MaxGen THEN gen + 1 ELSE gen
    /\ callerState' = [callerState EXCEPT ![c] = "idle"]
    /\ UNCHANGED <<closing, active, callerHandle>>

\* RuntimeTable::create() reclaims freed slot under the bumped generation
ReallocateSlot ==
    /\ inUse = FALSE
    /\ gen < MaxGen
    /\ ~(gen \in freedGen)
    /\ inUse' = TRUE
    /\ closing' = FALSE
    /\ UNCHANGED <<gen, active, freedGen, callerState, callerHandle>>

Next ==
    \/ (\E c \in Callers :
           CaptureHandle(c)
        \/ TryAcquire(c)
        \/ ReleaseHandler(c)
        \/ BeginClose(c)
        \/ TimeoutClose(c)
        \/ FinishClose(c))
    \/ ReallocateSlot

Spec == Init /\ [][Next]_vars /\ WF_vars(Next)

\* ---- SAFETY INVARIANTS ----
TypeOK ==
    /\ inUse \in BOOLEAN
    /\ gen \in 1..MaxGen
    /\ closing \in BOOLEAN
    /\ active \in 0..Cardinality(Callers)
    /\ freedGen \subseteq (1..MaxGen)
    /\ \A c \in Callers : callerState[c] \in {"idle", "in_handler", "closing_wait"}
    /\ \A c \in Callers : callerHandle[c] \in 1..MaxGen

\* Theorem 1a: NO caller is ever inside a handler for an already-freed generation (Zero UAF)
NoUseAfterFree ==
    \A c \in Callers :
        (callerState[c] = "in_handler") => ~(callerHandle[c] \in freedGen)

\* Theorem 1b: NO caller is ever inside a handler while the slot is deallocated
NoExecutionWhileUnallocated ==
    \A c \in Callers :
        (callerState[c] = "in_handler") => (inUse /\ callerHandle[c] = gen)

\* Theorem 1c: Active counter ALWAYS equals exact cardinality of callers in handler
ActiveCountExact ==
    active = Cardinality({c \in Callers : callerState[c] = "in_handler"})

=============================================================================
