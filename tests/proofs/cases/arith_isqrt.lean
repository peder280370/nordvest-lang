import Nordvest
open Std.WP Nv

def isqrt (n : Int) : Id Int
  requires 0 ≤ n
  ensures (result : Int) => result ^ 2 ≤ n ∧ n < (result + 1) ^ 2
:= do
  let mut r : Int := 0
  while (r + 1) ^ 2 ≤ n
    invariant exit => (0 ≤ r ∧ r ^ 2 ≤ n) ∧ (exit → ¬ (r + 1) ^ 2 ≤ n)
    decreasing (n - r ^ 2).toNat
  do
    r := r + 1
  return r

/-- The model runs: the same definition is what a differential test executes. -/
example : (isqrt 17).run = 4 := by native_decide
