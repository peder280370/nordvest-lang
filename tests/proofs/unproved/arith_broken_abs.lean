import Nordvest
open Std.WP Nv

def brokenAbs (x : Int) : Id Int
  ensures (result : Int) => 0 ≤ result
:= do
  if x > 100 then return x - 100 + 100
  return x
