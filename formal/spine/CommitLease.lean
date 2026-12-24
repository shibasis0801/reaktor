-- Only a root commitment in the active state holds a lease.
def holds (s : Nat) (child : Bool) : Nat := if s = 2 ∧ child = false then 1 else 0

theorem parent_exclusive (s : Nat) : holds s true = 0 := by simp [holds]

#eval IO.println ("VECTOR " ++ toString [holds 0 false, holds 2 false, holds 2 true, holds 5 false])
