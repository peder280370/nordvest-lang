import Nordvest
open Std.WP Nv

/-!
An early `return` inside a loop. The emitter turns it into a `ret` variable and a `break`, and adds
to the invariant that a value returned early satisfies the function's postcondition. The Nordvest
programmer writes only the invariant for the iterations that continue.
-/

def find (xs : List Int) (key : Int) : Id Int
  ensures (result : Int) =>
    (result = -1 ∧ key ∉ xs) ∨ (0 ≤ result ∧ result < len xs ∧ xs[result.toNat]? = some key)
:= do
  let mut i : Int := 0
  let mut ret : Option Int := none
  for x in xs
    invariant seen rest => match ret with
      | none => i = len seen ∧ key ∉ seen
      | some v => rest = [] ∧
        ((v = -1 ∧ key ∉ xs) ∨ (0 ≤ v ∧ v < len xs ∧ xs[v.toNat]? = some key))
  do
    if x = key then
      ret := some i
      break
    i := i + 1
  if let some v := ret then return v
  return -1
where finally
  | spec => nv_hint find
