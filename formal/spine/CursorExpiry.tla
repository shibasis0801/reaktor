---- MODULE CursorExpiry ----
EXTENDS Naturals
VARIABLES value, now
vars == <<value, now>>
Init == value = 0 /\ now = 10
Tick == now < 15 /\ now' = now + 1 /\ value' = IF now' >= 13 THEN 1 ELSE value
Next == Tick \/ (now = 15 /\ UNCHANGED vars)
Safety == (value = 1) <=> (now >= 10 + 3)
====
