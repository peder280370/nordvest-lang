import Nordvest
open Nv

/-!
`Set<T>` is documented as "distinct values, in insertion order", and `toArray()` shows that order.
Its model is therefore a list without duplicates, not a mathematical set.
-/

abbrev Set (α : Type) := List α

variable {α : Type} [DecidableEq α]

/-- `invariant` of the model: no value twice. -/
def Set.inv (s : Set α) : Prop := s.Nodup

def Set.add (s : Set α) (item : α) : Bool × Set α :=
  if item ∈ s then (false, s) else (true, s ++ [item])
def Set.contains (s : Set α) (item : α) : Bool := decide (item ∈ s)
def Set.size (s : Set α) : Int := len s
def Set.toArray (s : Set α) : List α := s

theorem Set.add_inv (s : Set α) (item : α) (h : s.inv) : (s.add item).2.inv := by
  unfold Set.add Set.inv at *
  split
  · exact h
  · simp [List.nodup_append, h]; grind

theorem Set.contains_add (s : Set α) (item : α) : (s.add item).2.contains item = true := by
  unfold Set.add Set.contains
  split <;> simp [*]

/-- Adding never reorders what was there: the order a caller sees through `toArray` is kept. -/
theorem Set.add_keeps_order (s : Set α) (item : α) : s.toArray <+: (s.add item).2.toArray := by
  unfold Set.add Set.toArray
  split
  · exact List.prefix_refl s
  · exact List.prefix_append s [item]

/-- The first `add` of a value reports true and grows the set by one. -/
theorem Set.add_new (s : Set α) (item : α) (h : item ∉ s) :
    (s.add item).1 = true ∧ (s.add item).2.size = s.size + 1 := by
  simp [Set.add, Set.size, h]
