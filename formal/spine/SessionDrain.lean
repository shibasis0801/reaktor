-- Fencing is closed after either fence or close.
def fence (s : Nat) : Int := if s < 7 then 7 else -1

theorem fence_closed (s : Nat) : fence s = -1 ↔ 7 ≤ s := by
  unfold fence
  split <;> omega

#eval IO.println ("VECTOR " ++ toString ((List.range 9).map fence))
