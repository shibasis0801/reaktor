---- MODULE ChoiceMask ----
EXTENDS Naturals
VARIABLE value
vars == <<value>>
Init == value = 0
Finish == value = 0 /\ value' \in {1, 2}
Next == Finish \/ (value # 0 /\ UNCHANGED vars)
Safety == value \in 0..2
====
