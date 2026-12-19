import Nordvest
open Std.WP Nv

def total (xs : List Int) : Id Int
  ensures (result : Int) => result = xs.sum
:= do
  let mut s : Int := 0
  for x in xs
    invariant pref _ => s = pref.sum
  do
    s := s + x
  return s
