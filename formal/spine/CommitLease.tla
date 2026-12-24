---- MODULE CommitLease ----
EXTENDS Naturals
VARIABLES value, held
vars == <<value, held>>
Init == value = 0 /\ held = FALSE
Activate == value = 0 /\ value' = 2 /\ held' = TRUE
Release == value = 2 /\ value' = 5 /\ held' = FALSE
Next == Activate \/ Release \/ (value = 5 /\ UNCHANGED vars)
Safety == held <=> (value = 2)
====
