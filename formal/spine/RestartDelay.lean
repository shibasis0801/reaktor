def delayMs (attempt : Nat) :=
  if attempt = 0 then 0 else min 5000 (10 * 2 ^ (min 20 (attempt - 1)))

theorem capped (n : Nat) : delayMs n ≤ 5000 := by
  unfold delayMs
  split
  · decide
  · omega

#eval IO.println ("VECTOR " ++ toString ((List.range 13).map delayMs))
