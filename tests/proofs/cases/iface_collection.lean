import Nordvest
open Nv

/-!
    interface Collection<T>
        model → [T]
        fn size() → int
            ensures result == len(model)

An interface with a model is a type class. Generic code is proved once, against the list.
-/

class Collection (C : Type) (α : outParam Type) where
  model : C → List α
  size : C → Int
  size_spec : ∀ c, size c = len (model c)

open Collection

/-- `fn isEmpty<C: Collection<T>>(c: C) → bool` with `ensures result == (len(c.model) == 0)` -/
def isEmpty [Collection C α] (c : C) : Bool := size c == 0

theorem isEmpty.spec [Collection C α] (c : C) : isEmpty c = true ↔ model c = [] := by
  simp [isEmpty, size_spec, List.length_eq_zero_iff]

/-- `∑ x ∈ c: x` over any collection of `int` -/
def sumAll [Collection C Int] (c : C) : Int := (model c).sum

/-! Two implementations: an array, and a stack that keeps its newest element first. -/

instance : Collection (List α) α where
  model xs := xs
  size xs := len xs
  size_spec _ := rfl

structure Stack (α : Type) where
  newestFirst : List α

instance : Collection (Stack α) α where
  model s := s.newestFirst.reverse
  size s := len s.newestFirst
  size_spec s := by simp

def Stack.push (s : Stack α) (item : α) : Stack α := ⟨item :: s.newestFirst⟩

/-- A generic fact, used at a particular implementation. -/
theorem sumAll_push (s : Stack Int) (item : Int) : sumAll (s.push item) = sumAll s + item := by
  simp [sumAll, model, Stack.push, List.sum_append]

example : isEmpty (Stack.mk ([] : List Int)) = true := by simp [isEmpty.spec, model]
