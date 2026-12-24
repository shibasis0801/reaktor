---- MODULE SessionDrain ----
EXTENDS Naturals
VARIABLES value, verified
vars == <<value, verified>>
Init == value = 0 /\ verified = FALSE
Hello == value \in {0,2,4} /\ value' = value + 1 /\ UNCHANGED verified
Receive == value \in {0,1} /\ value' = value + 2 /\ UNCHANGED verified
Authenticate == value \in {2,3} /\ value' = value + 2 /\ verified' = TRUE
Drain == value = 5 /\ value' = 6 /\ UNCHANGED verified
Fence == value < 7 /\ value' = 7 /\ UNCHANGED verified
Close == value < 8 /\ value' = 8 /\ UNCHANGED verified
Next == Hello \/ Receive \/ Authenticate \/ Drain \/ Fence \/ Close \/ (value = 8 /\ UNCHANGED vars)
Safety == value \in 0..8 /\ (value \in {5,6} => verified)
====
