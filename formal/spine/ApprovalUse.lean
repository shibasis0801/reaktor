-- Pending, approved, denied, used, expired. A closed move returns -1.
def useApproval (s : Nat) : Int := if s = 1 then 3 else -1

theorem single_use (s : Nat) (h : useApproval s = 3) : s = 1 ∧ useApproval 3 = -1 :=
  by
    simp [useApproval] at h ⊢
    exact h

#eval IO.println ("VECTOR " ++ toString ((List.range 5).map useApproval))
