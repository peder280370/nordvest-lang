import Nordvest
open Std.WP Nv

inductive Expr where
  | Num (value : Int)
  | Add (left right : Expr)
  | Mul (left right : Expr)

def eval : Expr → Int
  | .Num value => value
  | .Add left right => eval left + eval right
  | .Mul left right => eval left * eval right

def simplify : Expr → Expr
  | .Add left right =>
    match simplify left, simplify right with
    | .Num 0, r => r
    | l, .Num 0 => l
    | l, r => .Add l r
  | .Mul left right =>
    match simplify left, simplify right with
    | .Num 1, r => r
    | l, .Num 1 => l
    | l, r => .Mul l r
  | e => e

/-- `ensures eval(result) == eval(e)` -/
theorem simplify.spec (e : Expr) : eval (simplify e) = eval e := by
  fun_induction simplify e <;> grind [eval]
