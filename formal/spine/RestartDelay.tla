---- MODULE RestartDelay ----
EXTENDS Naturals
VARIABLE value
vars == <<value>>
Init == value = 0
Restart == value' = IF value = 0 THEN 10 ELSE IF value < 2500 THEN 2 * value ELSE 5000
Next == Restart
Safety == value \in 0..5000
====
