def expired (seen lease now : Nat) := if seen + lease ≤ now then 1 else 0

theorem expiry_monotone (s l a b : Nat) (h : a ≤ b) (e : expired s l a = 1) : expired s l b = 1 := by
  simp [expired] at e ⊢
  omega

#eval IO.println ("VECTOR " ++ toString ((List.range 6).map fun n => expired 10 3 (10 + n)))
