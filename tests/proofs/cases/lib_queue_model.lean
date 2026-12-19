import Nordvest
open Nv

/-! What clients see: a `Queue<T>` is its model, a list. -/

abbrev Queue (α : Type) := List α

def Queue.enqueue (q : Queue α) (item : α) : Queue α := q ++ [item]
def Queue.dequeue (q : Queue α) : Option α × Queue α := (q.head?, q.drop 1)
def Queue.size (q : Queue α) : Int := len q

/-! The body in `std.collections`, translated as written. Only the library's own proof sees it. -/

namespace Impl

structure Queue (α : Type) where
  items : List α
  head : Int

variable {α : Type}

/-- `model → items.drop(head)` -/
def Queue.model (q : Queue α) : List α := q.items.drop q.head.toNat

/-- The class invariant the refinement needs: `invariant 0 ≤ head ∧ head ≤ len(items)` -/
def Queue.inv (q : Queue α) : Prop := 0 ≤ q.head ∧ q.head ≤ len q.items

def Queue.enqueue (q : Queue α) (item : α) : Queue α :=
  { q with items := q.items ++ [item] }

def Queue.dequeue [Inhabited α] (q : Queue α) : Option α × Queue α :=
  if q.head ≥ len q.items then (none, q)
  else
    let x := q.items[q.head]!
    let head := q.head + 1
    if head > 32 ∧ head * 2 > len q.items then
      (some x, { items := q.items.drop head.toNat, head := 0 })
    else
      (some x, { q with head := head })

def Queue.size (q : Queue α) : Int := len q.items - q.head

end Impl

/-! Refinement: every method of the body does to the model what the model's method says. -/

variable {α : Type}

theorem queue_enqueue_refines (q : Impl.Queue α) (item : α) (h : q.inv) :
    (q.enqueue item).model = _root_.Queue.enqueue q.model item ∧ (q.enqueue item).inv := by
  obtain ⟨h0, h1⟩ := h
  simp only [Impl.Queue.enqueue, Impl.Queue.model, _root_.Queue.enqueue, Impl.Queue.inv, len_eq] at *
  constructor
  · rw [List.drop_append_of_le_length (by omega)]
  · simp; omega

theorem queue_size_refines (q : Impl.Queue α) (h : q.inv) :
    q.size = _root_.Queue.size q.model := by
  obtain ⟨h0, h1⟩ := h
  simp only [Impl.Queue.size, Impl.Queue.model, _root_.Queue.size, len_eq, List.length_drop] at *
  omega

theorem queue_dequeue_refines [Inhabited α] (q : Impl.Queue α) (h : q.inv) :
    (q.dequeue.1, q.dequeue.2.model) = _root_.Queue.dequeue q.model ∧ q.dequeue.2.inv := by
  obtain ⟨h0, h1⟩ := h
  simp only [len_eq] at h0 h1
  unfold Impl.Queue.dequeue
  simp only [len_eq, _root_.Queue.dequeue, Impl.Queue.model, Impl.Queue.inv]
  by_cases hge : q.head ≥ (q.items.length : Int)
  · have : q.items.length ≤ q.head.toNat := by omega
    simp [hge, List.drop_of_length_le this]
    omega
  · have hlt : q.head.toNat < q.items.length := by omega
    have hx : q.items[q.head]! = q.items[q.head.toNat] := get!_eq h0 (by omega)
    have h1' : (q.head + 1).toNat = q.head.toNat + 1 := by omega
    by_cases hc : q.head + 1 > 32 ∧ (q.head + 1) * 2 > (q.items.length : Int)
    · simp [hge, hc, hx, h1', List.head?_drop, hlt]
    · simp [hge, hc, hx, h1', List.head?_drop, hlt]
      omega
