---- MODULE ApprovalUse ----
EXTENDS Naturals
VARIABLES value, uses
vars == <<value, uses>>
Init == value = 0 /\ uses = 0
Approve == value = 0 /\ value' = 1 /\ UNCHANGED uses
Use == value = 1 /\ value' = 3 /\ uses' = uses + 1
Reject == value \in {0,1} /\ value' \in {2,4} /\ UNCHANGED uses
Next == Approve \/ Use \/ Reject \/ (value \in {2,3,4} /\ UNCHANGED vars)
Safety == uses <= 1 /\ (value = 3 <=> uses = 1)
====
