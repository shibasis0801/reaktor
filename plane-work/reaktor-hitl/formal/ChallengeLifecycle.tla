---- MODULE ChallengeLifecycle ----
EXTENDS Naturals

CONSTANTS Requester, Reviewer, Outsider, Agent, Deadline, OpeningBinding, ReplacementBinding
VARIABLES phase, revision, settlements, settledBy

vars == <<phase, revision, settlements, settledBy>>
Live == {"Pending", "Notified", "Claimed"}
Terminal == {"Resolved", "Declined", "Cancelled", "Expired", "Superseded"}
Actors == {Requester, Reviewer, Outsider, Agent}
Human == {Requester, Reviewer, Outsider}
Audience == {Requester, Reviewer, Agent}
Independent == (Human \intersect Audience) \ {Requester}
Times == {Deadline - 1, Deadline}
Bindings == {OpeningBinding, ReplacementBinding}

Init == /\ phase = "Pending"
        /\ revision = 0
        /\ settlements = 0
        /\ settledBy = ""

LiveAt(expectedRevision) == phase \in Live /\ expectedRevision = revision

Progress(nextPhase) == /\ phase' = nextPhase
                       /\ revision' = revision + 1
                       /\ UNCHANGED <<settlements, settledBy>>

Settle(nextPhase, actor) == /\ phase' = nextPhase
                            /\ revision' = revision + 1
                            /\ settlements' = settlements + 1
                            /\ settledBy' = actor

Notify == phase = "Pending" /\ Progress("Notified")

Claim(actor, expectedRevision, now) ==
    /\ phase \in {"Pending", "Notified"}
    /\ LiveAt(expectedRevision) /\ now < Deadline /\ actor \in Independent
    /\ Progress("Claimed")

Resolve(actor, expectedRevision, now) ==
    /\ LiveAt(expectedRevision) /\ now < Deadline /\ actor \in Independent
    /\ Settle("Resolved", actor)

Decline(actor, expectedRevision, now) ==
    /\ LiveAt(expectedRevision) /\ now < Deadline /\ actor \in Independent
    /\ Settle("Declined", actor)

Cancel(actor, expectedRevision, now) ==
    /\ LiveAt(expectedRevision) /\ now < Deadline /\ actor \in Human \intersect Audience
    /\ Settle("Cancelled", actor)

Expire(expectedRevision, now) ==
    /\ LiveAt(expectedRevision) /\ now >= Deadline
    /\ Settle("Expired", "")

Supersede(expectedRevision, binding) ==
    /\ LiveAt(expectedRevision) /\ binding \in Bindings \ {OpeningBinding}
    /\ Settle("Superseded", "")

Next ==
    \/ Notify
    \/ \E actor \in Actors, expected \in 0..3, now \in Times:
        \/ Claim(actor, expected, now)
        \/ Resolve(actor, expected, now)
        \/ Decline(actor, expected, now)
        \/ Cancel(actor, expected, now)
    \/ \E expected \in 0..3, now \in Times: Expire(expected, now)
    \/ \E expected \in 0..3, binding \in Bindings: Supersede(expected, binding)
    \/ phase \in Terminal /\ UNCHANGED vars

Spec == Init /\ [][Next]_vars

TypeOK == /\ phase \in Live \union Terminal
          /\ revision \in 0..3
          /\ settlements \in 0..1
          /\ settledBy \in Actors \union {""}
SingleSettlement == settlements = IF phase \in Terminal THEN 1 ELSE 0
IndependentDecision == (phase \in {"Resolved", "Declined"}) => settledBy \in Independent
SystemSettlement == (phase \in {"Expired", "Superseded"}) => settledBy = ""
====
