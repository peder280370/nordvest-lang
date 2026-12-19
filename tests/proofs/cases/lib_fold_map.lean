import Nordvest
open Std.WP Nv

/-! `listMap`, `listFold` and `∑` reach Lean as `List.map`, `List.foldl` and `List.sum`. -/

def sumOfSquares (xs : List Int) : Int :=
  (xs.map (fun x => x ^ 2)).foldl (fun acc x => acc + x) 0

/-- `ensures result == ∑ x ∈ xs: x^2` -/
theorem sumOfSquares.spec (xs : List Int) : sumOfSquares xs = (xs.map (fun x => x ^ 2)).sum := by
  simp [sumOfSquares, List.sum_eq_foldl]

/-- `ensures result ≥ 0` -/
theorem sumOfSquares.nonneg (xs : List Int) : 0 ≤ sumOfSquares xs := by
  rw [sumOfSquares.spec]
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
