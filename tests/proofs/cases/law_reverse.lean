import Nordvest
open Nv

/-- `∀ xs ∈ arbitrary<[int]>(): xs.reversed().reversed() == xs` -/
@[simp] theorem law_reverse_reverse (xs : List Int) : xs.reverse.reverse = xs := by simp

/-- `∀ (xs, ys) ∈ arbitrary<([int], [int])>(): len(xs + ys) == len(xs) + len(ys)` -/
theorem law_len_append (xs ys : List Int) : len (xs ++ ys) = len xs + len ys := by simp
