---- MODULE FlightSettlement ----
EXTENDS Naturals
VARIABLES value, started
vars == <<value, started>>
Init == value = 0 /\ started = FALSE
Start == value = 0 /\ value' = 1 /\ started' = TRUE
Lapse == value = 1 /\ value' = 5 /\ UNCHANGED started
Result == value = 1 /\ value' \in {2,3} /\ UNCHANGED started
Stop == value \in {0,1} /\ value' \in {4,5} /\ UNCHANGED started
Next == Start \/ Lapse \/ Result \/ Stop \/ (value >= 2 /\ UNCHANGED vars)
Safety == value \in 0..5 /\ (value \in {2,3} => started)
====
