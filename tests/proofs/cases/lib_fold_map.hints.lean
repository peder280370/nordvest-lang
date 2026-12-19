import Nordvest
open Nv

/-!
Hints for `lib_fold_map.nv`, written by hand and never regenerated. `nv prove` puts this text in
front of the definitions of the program, after the library functions it uses, so a `hint` here is
in force when the contract of the function is checked. The `import` makes it a Lean file by itself.
-/

theorem sum_squares_nonneg (xs : List Int) : 0 ≤ (xs.map (fun x => x ^ 2)).sum := by
  induction xs with
  | nil => simp
  | cons x xs ih =>
    simp only [List.map_cons, List.sum_cons]
    have : 0 ≤ x ^ 2 := by
      first
        | exact Int.sq_nonneg x
        | (rw [Int.pow_succ, Int.pow_succ, Int.pow_zero, Int.one_mul]; exact Int.mul_self_nonneg x)
        | grind
    omega

theorem foldl_add_eq_sum (xs : List Int) : xs.foldl (fun acc x => acc + x) 0 = xs.sum := by
  simp [List.sum_eq_foldl]

hint sumOfSquares =>
  all_goals simp only [listFold, listMap]
  all_goals first
    | exact foldl_add_eq_sum _
    | (rw [foldl_add_eq_sum]; exact sum_squares_nonneg _)
