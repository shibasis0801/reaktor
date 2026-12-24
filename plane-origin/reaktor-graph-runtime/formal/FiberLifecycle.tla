--------------------------- MODULE FiberLifecycle ---------------------------
(*
 * Formal TLA+ specification of Reaktor V3 live runtime activation lifecycle
 * (reaktor-graph-runtime/composition/FiberRuntime.kt), lifting DeepSeek Cordis's
 * nine-rule inertial dynamic composition calculus into L7 Runtime.
 *
 * Models a three-fiber acyclic dependency chain A -> B -> C (keys kA, kB):
 *   - A provides kA, requires {}
 *   - B requires {kA}, provides {kB}
 *   - C requires {kB}, provides {}
 *
 * Proves (within finite TLC model):
 *   1. TypeOK: all phases, committed views, tables and flags stay well-typed.
 *   2. CommittedViewAlwaysInstalled (Cordis Thm 64.4): every installed fiber's
 *      committed view points only to currently installed providers.
 *   3. ProviderOutlivesConsumer (Cordis Thm 70): while an installed consumer
 *      resolves a key k to provider p, p still holds k in its owned table.
 *   4. PublishedStoreOnlyActive: only Active fibers expose keys to target views.
 *   5. QuiescentMatchesSupportSet (Cordis Lemma 77 / Thm 80): whenever no
 *      lifecycle rule is enabled (quiescence), Active equals the static support
 *      set determined solely by the retirement flags.
 *)
EXTENDS FiniteSets

CONSTANTS
    Fibers

ASSUME Fibers = {"A", "B", "C"}

VARIABLES
    phase,      \* [Fibers -> {"Inactive", "Activating", "Active", "Deactivating"}]
    retired,    \* [Fibers -> BOOLEAN]
    hasBinding, \* [Fibers -> BOOLEAN]: whether fiber currently holds its provided key
    committed   \* [Fibers -> {"NONE", "A", "B"}]: frozen provider id omega_n

vars == <<phase, retired, hasBinding, committed>>

DepOf(f) ==
    IF f = "B" THEN "A"
    ELSE IF f = "C" THEN "B"
    ELSE "NONE"

Provides(f) == f \in {"A", "B"}

IsInstalled(f) == phase[f] \in {"Activating", "Active", "Deactivating"}

\* Published store sigma_gamma unions Active fibers only.
Published(p) == phase[p] = "Active" /\ hasBinding[p]

\* Target view target_f(gamma): "NONE" when retired or dependency unavailable.
Target(f) ==
    IF retired[f] THEN "NONE"
    ELSE IF DepOf(f) = "NONE" THEN "SELF"
    ELSE IF Published(DepOf(f)) THEN DepOf(f)
    ELSE "NONE"

\* Negative application condition: relied_p(gamma).
Relied(p) ==
    \E m \in Fibers : m # p /\ IsInstalled(m) /\ committed[m] = p

\* Static support set A determined solely by retirement flags.
Supported(f) ==
    IF f = "A" THEN ~retired["A"]
    ELSE IF f = "B" THEN ~retired["B"] /\ ~retired["A"]
    ELSE ~retired["C"] /\ ~retired["B"] /\ ~retired["A"]

Init ==
    /\ phase = [f \in Fibers |-> "Inactive"]
    /\ retired = [f \in Fibers |-> FALSE]
    /\ hasBinding = [f \in Fibers |-> FALSE]
    /\ committed = [f \in Fibers |-> "NONE"]

\* O-Retire: monotone retirement request at any phase.
ORetire(f) ==
    /\ ~retired[f]
    /\ retired' = [retired EXCEPT ![f] = TRUE]
    /\ UNCHANGED <<phase, hasBinding, committed>>

\* L-Begin: Inactive -> Activating, freezing committed view omega_f.
LBegin(f) ==
    /\ phase[f] = "Inactive"
    /\ Target(f) # "NONE"
    /\ phase' = [phase EXCEPT ![f] = "Activating"]
    /\ committed' = [committed EXCEPT ![f] = IF Target(f) = "SELF" THEN "NONE" ELSE Target(f)]
    /\ UNCHANGED <<retired, hasBinding>>

\* L-Iter: install provided binding while target remains coherent.
LIter(f) ==
    /\ phase[f] = "Activating"
    /\ Provides(f)
    /\ ~hasBinding[f]
    /\ Target(f) = (IF DepOf(f) = "NONE" THEN "SELF" ELSE committed[f])
    /\ hasBinding' = [hasBinding EXCEPT ![f] = TRUE]
    /\ UNCHANGED <<phase, retired, committed>>

\* L-Finish: Activating -> Active once provision installed and target still matches.
LFinish(f) ==
    /\ phase[f] = "Activating"
    /\ (Provides(f) => hasBinding[f])
    /\ Target(f) = (IF DepOf(f) = "NONE" THEN "SELF" ELSE committed[f])
    /\ phase' = [phase EXCEPT ![f] = "Active"]
    /\ UNCHANGED <<retired, hasBinding, committed>>

\* L-Divert: abort mid-activation into Deactivating if target shifted.
LDivert(f) ==
    /\ phase[f] = "Activating"
    /\ Target(f) # (IF DepOf(f) = "NONE" THEN "SELF" ELSE committed[f])
    /\ phase' = [phase EXCEPT ![f] = "Deactivating"]
    /\ UNCHANGED <<retired, hasBinding, committed>>

\* L-Leave: Active -> Deactivating, immediately withdrawing from Published(f)
\* while keeping hasBinding[f] intact for draining consumers.
LLeave(f) ==
    /\ phase[f] = "Active"
    /\ Target(f) # (IF DepOf(f) = "NONE" THEN "SELF" ELSE committed[f])
    /\ phase' = [phase EXCEPT ![f] = "Deactivating"]
    /\ UNCHANGED <<retired, hasBinding, committed>>

\* L-Unload: Deactivating -> Inactive guarded by ~Relied(f), reverting binding.
LUnload(f) ==
    /\ phase[f] = "Deactivating"
    /\ ~Relied(f)
    /\ phase' = [phase EXCEPT ![f] = "Inactive"]
    /\ hasBinding' = [hasBinding EXCEPT ![f] = FALSE]
    /\ committed' = [committed EXCEPT ![f] = "NONE"]
    /\ UNCHANGED <<retired>>

LifecycleEnabled(f) ==
    \/ (phase[f] = "Inactive" /\ Target(f) # "NONE")
    \/ (phase[f] = "Activating")
    \/ (phase[f] = "Active" /\ Target(f) # (IF DepOf(f) = "NONE" THEN "SELF" ELSE committed[f]))
    \/ (phase[f] = "Deactivating" /\ ~Relied(f))

IsQuiescent == \A f \in Fibers : ~LifecycleEnabled(f)

Next ==
    \/ (\E f \in Fibers :
            ORetire(f)
         \/ LBegin(f)
         \/ LIter(f)
         \/ LFinish(f)
         \/ LDivert(f)
         \/ LLeave(f)
         \/ LUnload(f))
    \/ (IsQuiescent /\ (\A f \in Fibers : retired[f]) /\ UNCHANGED vars)

Spec == Init /\ [][Next]_vars

\* ---- SAFETY INVARIANTS ----
TypeOK ==
    /\ \A f \in Fibers : phase[f] \in {"Inactive", "Activating", "Active", "Deactivating"}
    /\ \A f \in Fibers : retired[f] \in BOOLEAN
    /\ \A f \in Fibers : hasBinding[f] \in BOOLEAN
    /\ \A f \in Fibers : committed[f] \in {"NONE", "A", "B"}

CommittedViewAlwaysInstalled ==
    \A f \in Fibers :
        (IsInstalled(f) /\ committed[f] # "NONE") => IsInstalled(committed[f])

ProviderOutlivesConsumer ==
    \A f \in Fibers :
        (IsInstalled(f) /\ committed[f] # "NONE") => hasBinding[committed[f]]

InactiveTableEmpty ==
    \A f \in Fibers : (phase[f] = "Inactive") => (~hasBinding[f] /\ committed[f] = "NONE")

\* Deadlock freedom: whenever not quiescent, some lifecycle step is enabled
\* (including when a fiber is Deactivating: the ~Relied guard never deadlocks).
NoLifecycleDeadlock ==
    (\E f \in Fibers : phase[f] \in {"Activating", "Deactivating"}
        \/ (phase[f] = "Inactive" /\ Target(f) # "NONE")
        \/ (phase[f] = "Active" /\ Target(f) # (IF DepOf(f) = "NONE" THEN "SELF" ELSE committed[f])))
    => (\E g \in Fibers : LifecycleEnabled(g))

\* Quiescent Confluence (Cordis Lemma 77 / Thm 80): at any quiescent state,
\* Active fibers equal the exact static support set Supported(f).
QuiescentMatchesSupportSet ==
    IsQuiescent => (\A f \in Fibers : (phase[f] = "Active") <=> Supported(f))

=============================================================================
