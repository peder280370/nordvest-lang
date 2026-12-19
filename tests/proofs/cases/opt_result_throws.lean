import Nordvest
open Std.WP Nv

def half (n : Int) : Except String Int
  ensures (result : Int) => result * 2 = n
  throws (_e : String) => n < 0 ∨ n % 2 ≠ 0
:= do
  if n < 0 then throw "negative"
  if n % 2 ≠ 0 then throw "odd"
  return Int.tdiv n 2
