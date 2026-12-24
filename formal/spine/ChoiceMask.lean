-- Rows of a compiled three-state choice table. The open row has bits 1 and 2 set.
def allowed (s t : Nat) : Nat := if s = 0 then (6 / 2 ^ t) % 2 else 0

theorem terminal_closed (s t : Nat) (h : 0 < s) : allowed s t = 0 := by
  simp [allowed, Nat.ne_of_gt h]

def matrix := (List.range 3).flatMap fun s => (List.range 3).map (allowed s)
#eval IO.println ("VECTOR " ++ toString matrix)
