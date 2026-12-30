import Std.WP
import Std.Tactic.Do

/-!
The Nordvest prelude: what emitted Lean relies on. It ships with the compiler, as the C runtime
does, and `tests/proofs` builds this same file.
-/

namespace Nv

/-- `len(xs)`: a Nordvest length is an `int`. -/
def len (xs : List α) : Int := xs.length

@[simp, grind =] theorem len_eq (xs : List α) : len xs = xs.length := rfl

/-- `xs[i]` with an `int` index. Emitted code states the bounds as an `assert` in front of it. -/
instance : GetElem? (List α) Int α (fun xs i => 0 ≤ i ∧ i < xs.length) where
  getElem xs i h := xs[i.toNat]'(by omega)
  getElem? xs i := if 0 ≤ i then xs[i.toNat]? else none
  getElem! xs i := xs[i.toNat]!

/-- Inside its bounds, an `int` index reads the element at that position. -/
theorem get!_eq [Inhabited α] {xs : List α} {i : Int} (h0 : 0 ≤ i) (h1 : i < xs.length) :
    xs[i]! = xs[i.toNat]'(by omega) := by
  have hlt : i.toNat < xs.length := by omega
  show xs[i.toNat]! = _
  simp [hlt]

/-- Replacing one element is the elements before it, the new one, and the elements after. -/
@[grind =] theorem set_toNat_eq_take_drop {xs : List α} {i : Int} {v : α} (h0 : 0 ≤ i) (h1 : i < xs.length) :
    xs.set i.toNat v = xs.take i.toNat ++ [v] ++ xs.drop (i + 1).toNat := by
  have hlt : i.toNat < xs.length := by omega
  have hs : (i + 1).toNat = i.toNat + 1 := by omega
  rw [hs, List.set_eq_take_append_cons_drop]
  simp [hlt]

/-- One more element scanned without finding `key`. -/
@[grind .] theorem not_mem_take_succ [Inhabited α] {xs : List α} {i : Int} {key : α}
    (h0 : 0 ≤ i) (h1 : i < xs.length) (hn : key ∉ xs.take i.toNat) (hx : ¬ xs[i]! = key) :
    key ∉ xs.take (i + 1).toNat := by
  have hi : (i + 1).toNat = i.toNat + 1 := by omega
  have hlt : i.toNat < xs.length := by omega
  rw [hi, List.take_add_one]
  intro hmem
  rcases List.mem_append.mp hmem with h | h
  · exact hn h
  · simp [hlt] at h
    exact hx (by rw [get!_eq h0 h1, h])

/-- A scan that reached the end has seen everything. -/
@[grind =] theorem take_of_len_le {xs : List α} {i : Int} (h : (xs.length : Int) ≤ i) :
    xs.take i.toNat = xs :=
  List.take_of_length_le (by omega)

/-- The element at a position inside the bounds, as an optional lookup. -/
@[grind .] theorem getElem?_of_get! [Inhabited α] {xs : List α} {i : Int} {key : α}
    (h0 : 0 ≤ i) (h1 : i < xs.length) (hx : xs[i]! = key) : xs[i.toNat]? = some key := by
  have hlt : i.toNat < xs.length := by omega
  rw [get!_eq h0 h1] at hx
  simp [hlt, hx]

/-- `xs[i] == v` in a specification: the index is inside the bounds and the element there is `v`. -/
@[simp, grind =] theorem getElem?_int (xs : List α) (i : Int) :
    xs[i]? = if 0 ≤ i then xs[i.toNat]? else none := rfl

/-- Nothing is left of a list after dropping its length or more. -/
@[grind =] theorem drop_of_len_le {xs : List α} {i : Int} (h : (xs.length : Int) ≤ i) :
    xs.drop i.toNat = [] :=
  List.drop_of_length_le (by omega)

/-- Dropping one more. -/
@[grind =] theorem drop_succ_toNat {xs : List α} {i : Int} (h : 0 ≤ i) :
    xs.drop (i + 1).toNat = (xs.drop i.toNat).drop 1 := by
  have : (i + 1).toNat = i.toNat + 1 := by omega
  simp [this]

/-- The first of what is left after dropping `i` is the element at `i`. -/
@[grind =] theorem head?_drop_toNat [Inhabited α] {xs : List α} {i : Int} (h0 : 0 ≤ i)
    (h1 : i < xs.length) : (xs.drop i.toNat).head? = some xs[i]! := by
  have hlt : i.toNat < xs.length := by omega
  rw [get!_eq h0 h1]; simp [List.head?_drop, hlt]

/-- All but the last: `xs.take(max(len(xs) - 1, 0))`. -/
@[grind =] theorem take_len_pred {xs : List α} :
    xs.take (max ((xs.length : Int) - 1) 0).toNat = xs.dropLast := by
  have : (max ((xs.length : Int) - 1) 0).toNat = xs.length - 1 := by omega
  rw [this, List.dropLast_eq_take]

/-- The last of a list that has one, as `pop` takes it. -/
@[grind =] theorem getLast?_of_ne [Inhabited α] {xs : List α} (h : xs.length ≠ 0) :
    xs.getLast? = some xs.getLast! := by
  cases xs with
  | nil => simp at h
  | cons x xs => simp [List.getLast!_eq_getLast?_getD, List.getLast?_cons]

/-- The last of a list that has one, by its index. -/
@[grind =] theorem get!_len_pred [Inhabited α] {xs : List α} (h : xs.length ≠ 0) :
    xs[(xs.length : Int) - 1]! = xs.getLast! := by
  have h0 : (0 : Int) ≤ (xs.length : Int) - 1 := by omega
  have h1 : (xs.length : Int) - 1 < xs.length := by omega
  rw [get!_eq h0 h1]
  cases xs with
  | nil => simp at h
  | cons x xs => simp [List.getLast!_eq_getLast?_getD, List.getLast?_eq_getElem?]

/-!
A map `[K: V]` is the list of its entries in the order the keys were added, each key once.
-/

/-- `m[k] = v`: the value of a key that is there is replaced where it stands; a new key goes last. -/
def mapSet [DecidableEq κ] (m : List (κ × ν)) (k : κ) (v : ν) : List (κ × ν) :=
  if k ∈ m.map Prod.fst then m.map (fun p => if p.1 = k then (k, v) else p) else m ++ [(k, v)]

/-- `m.remove(k)` -/
def mapRemove [DecidableEq κ] (m : List (κ × ν)) (k : κ) : List (κ × ν) :=
  m.filter (fun p => p.1 ≠ k)

/-- Setting a key keeps the keys and their order, and adds a new key at the end. -/
@[simp, grind =] theorem keys_mapSet [DecidableEq κ] (m : List (κ × ν)) (k : κ) (v : ν) :
    (mapSet m k v).map Prod.fst = if k ∈ m.map Prod.fst then m.map Prod.fst else m.map Prod.fst ++ [k] := by
  unfold mapSet
  split
  · rw [List.map_map]; apply List.map_congr_left; intro p _; simp only [Function.comp]; split <;> simp_all
  · simp

/-- Removing a key takes it out of the keys and leaves the rest in their order. -/
@[simp, grind =] theorem keys_mapRemove [DecidableEq κ] (m : List (κ × ν)) (k : κ) :
    (mapRemove m k).map Prod.fst = (m.map Prod.fst).filter (fun x => x ≠ k) := by
  simp [mapRemove, List.filter_map, Function.comp_def]

/-- The integers from `a` up to but not including `b`: what `for i ∈ [a, b[` visits. -/
def range (a b : Int) : List Int := (List.range (b - a).toNat).map (fun (k : Nat) => a + (k : Int))

@[simp, grind =] theorem mem_range {a b x : Int} : x ∈ range a b ↔ a ≤ x ∧ x < b := by
  simp only [range, List.mem_map, List.mem_range]
  constructor
  · rintro ⟨k, hk, rfl⟩; omega
  · intro h; exact ⟨(x - a).toNat, by omega, by omega⟩

@[simp, grind =] theorem range_length {a b : Int} : (range a b).length = (b - a).toNat := by simp [range]

theorem range_getElem? (a b : Int) (k : Nat) :
    (range a b)[k]? = if k < (b - a).toNat then some (a + k) else none := by
  simp [range, List.getElem?_map]
  split <;> simp_all

/-- What a `for` loop is visiting is one of the things it ranges over. -/
@[grind →] theorem mem_of_visit {xs seen rest : List α} {x : α}
    (h : ForIn.toList xs = seen ++ x :: rest) : x ∈ xs := by
  simp at h
  simp [h]

/-- A loop over an interval from `a` is at `a` plus the number it has visited, and inside the interval. -/
@[grind →] theorem range_visit {a b i : Int} {seen rest : List Int}
    (h : ForIn.toList (range a b) = seen ++ i :: rest) : i = a + seen.length ∧ i < b := by
  simp at h
  have h1 : (range a b)[seen.length]? = some i := by simp [h]
  rw [range_getElem?] at h1
  split at h1
  · simp at h1; omega
  · simp at h1

/-- `a ÷ b`: division that rounds down. For a positive divisor it is Lean's `/`. -/
def idiv (a b : Int) : Int := Int.fdiv a b

/-- `a % b`: what is left of the division that rounds down, so it has the sign of `b`, and `a = idiv a b * b + imod a b`. -/
def imod (a b : Int) : Int := Int.fmod a b

@[simp, grind =] theorem idiv_of_pos {a b : Int} (h : 0 < b) : idiv a b = a / b := by
  simp [idiv, Int.fdiv_eq_ediv_of_nonneg _ (Int.le_of_lt h)]

@[simp, grind =] theorem imod_of_pos {a b : Int} (h : 0 < b) : imod a b = a % b := by
  simp [imod, Int.fmod_eq_emod_of_nonneg _ (Int.le_of_lt h)]

/-- The position of the first `key` in `xs`, or -1. -/
def firstIndexOf [BEq α] (xs : List α) (key : α) : Int :=
  match xs.idxOf? key with
  | some i => i
  | none => -1

end Nv

/-!
Proof hints. Every emitted contract ends in `nv_hint f`, which does nothing unless the hints file
of the program, `<name>.hints.lean`, owned by the user and never regenerated, says what to do for `f`:

    hint indexOf => all_goals grind [some_lemma]

`nv prove` puts the hints file in front of the definitions. The tactics of a hint may still name
what is defined after it, the function itself included.
-/
syntax "nv_hint " ident : tactic
macro_rules | `(tactic| nv_hint $_) => `(tactic| skip)

/-- `hint f => tactics`: what closes the goals that Lean leaves of the contract of `f`. -/
syntax "hint " ident " => " tacticSeq : command
macro_rules
  | `(hint $f:ident => $t:tacticSeq) =>
    `(set_option hygiene false in macro_rules | `(tactic| nv_hint $f) => `(tactic| ($t)))
