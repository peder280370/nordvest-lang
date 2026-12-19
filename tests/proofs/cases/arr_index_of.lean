import Nordvest
open Std.WP Nv

def indexOf (xs : List Int) (key : Int) : Id Int
  ensures (result : Int) =>
    (result = -1 ∧ key ∉ xs) ∨ (0 ≤ result ∧ result < len xs ∧ xs[result.toNat]? = some key)
:= do
  let mut i : Int := 0
  let mut found : Int := -1
  while i < len xs ∧ found = -1
    invariant exit =>
      (0 ≤ i ∧ i ≤ len xs ∧
        (found = -1 → key ∉ xs.take i.toNat) ∧
        (found ≠ -1 → 0 ≤ found ∧ found < len xs ∧ xs[found.toNat]? = some key)) ∧
      (exit → ¬ (i < len xs ∧ found = -1))
    decreasing (len xs - i).toNat + (if found = -1 then 1 else 0)
  do
    if xs[i]! = key then
      found := i
    else
      i := i + 1
  return found
where finally
  | spec => nv_hint indexOf
