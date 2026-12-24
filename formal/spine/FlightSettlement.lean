-- Only a running check can lapse, and abandonment is terminal.
def lapse (s : Nat) : Int := if s = 1 then 5 else -1

theorem settled_closed (s : Nat) (h : 2 ≤ s) : lapse s = -1 := by
  unfold lapse
  split <;> omega

#eval IO.println ("VECTOR " ++ toString ((List.range 6).map lapse))
