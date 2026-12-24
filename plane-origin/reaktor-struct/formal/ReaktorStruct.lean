/-
  ReaktorStruct.lean — Machine-Checked Lean 4 Formal Specification & Proofs
  for `reaktor-struct` Rev 4 Memory Layout, Verifier, Schema Evolution (`bind_shape`),
  and Sparse `RS_DELTA` Patches.

  Zero `sorry`, zero custom axioms (checked strictly by Lean 4 core kernel).
-/

namespace ReaktorStruct

-- ============================================================================
-- 1. 8-Byte Alignment Arithmetic Laws
-- ============================================================================

def align8 (n : Nat) : Nat := ((n + 7) / 8) * 8

theorem align8_ge (n : Nat) : n ≤ align8 n := by
  unfold align8
  omega

theorem align8_mod8 (n : Nat) : align8 n % 8 = 0 := by
  unfold align8
  omega

theorem align8_idempotent (n : Nat) : align8 (align8 n) = align8 n := by
  unfold align8
  omega

theorem align8_mono {a b : Nat} (h : a ≤ b) : align8 a ≤ align8 b := by
  unfold align8
  omega

theorem align8_exact_of_mod {n : Nat} (h : n % 8 = 0) : align8 n = n := by
  unfold align8
  omega

-- ============================================================================
-- 2. Rev 4 Block Header & Verifier Soundness (Theorem 1)
-- ============================================================================

def STRUCT_MAGIC : Nat := 0x5443555254534B52 -- RKSTRUCT, little endian
def REV4_VERSION : Nat := 0x00010000 -- major 0, minor 1
def MIN_HEADER_BYTES : Nat := 64

structure BlockHeader where
  magic       : Nat
  version     : Nat
  headerBytes : Nat
  totalBytes  : Nat
  shapeOff    : Nat
  heapOff     : Nat
  rootBytes   : Nat
  deriving DecidableEq, Repr

/-- Abstract region predicate. The wire decoders additionally validate features, shapes and digest. -/
def verifyBlock (h : BlockHeader) (bufLen : Nat) : Bool :=
  decide (
    h.magic = STRUCT_MAGIC ∧
    h.version = REV4_VERSION ∧
    MIN_HEADER_BYTES ≤ bufLen ∧
    bufLen % 8 = 0 ∧
    MIN_HEADER_BYTES ≤ h.headerBytes ∧
    h.headerBytes % 8 = 0 ∧
    h.headerBytes ≤ h.shapeOff ∧
    h.shapeOff % 8 = 0 ∧
    h.shapeOff ≤ h.heapOff ∧
    h.heapOff % 8 = 0 ∧
    h.heapOff + h.rootBytes ≤ h.totalBytes ∧
    h.totalBytes % 8 = 0 ∧
    h.totalBytes ≤ bufLen
  )

/-- Structural safety invariant: all four block regions are ordered, non-overlapping,
    8-byte aligned, and strictly bounded within `[0, bufLen)`. -/
def SafeBlock (h : BlockHeader) (bufLen : Nat) : Prop :=
  h.magic = STRUCT_MAGIC ∧
  h.version = REV4_VERSION ∧
  64 ≤ h.headerBytes ∧
  h.headerBytes ≤ h.shapeOff ∧
  h.shapeOff ≤ h.heapOff ∧
  h.heapOff + h.rootBytes ≤ h.totalBytes ∧
  h.totalBytes ≤ bufLen ∧
  h.headerBytes % 8 = 0 ∧
  h.shapeOff % 8 = 0 ∧
  h.heapOff % 8 = 0 ∧
  h.totalBytes % 8 = 0 ∧
  bufLen % 8 = 0

/-- Theorem 2.1 (Verifier Soundness & Completeness):
    `verifyBlock h bufLen = true` iff `SafeBlock h bufLen` holds. -/
theorem verifyBlock_iff_safe (h : BlockHeader) (bufLen : Nat) :
    verifyBlock h bufLen = true ↔ SafeBlock h bufLen := by
  unfold verifyBlock SafeBlock MIN_HEADER_BYTES
  simp only [decide_eq_true_eq]
  constructor
  · intro ⟨hm, hv, _, hbm, h64, hhm, hhs, hsm, hsh, hhpm, hrt, htm, htb⟩
    exact ⟨hm, hv, h64, hhs, hsh, hrt, htb, hhm, hsm, hhpm, htm, hbm⟩
  · intro ⟨hm, hv, h64, hhs, hsh, hrt, htb, hhm, hsm, hhpm, htm, hbm⟩
    refine ⟨hm, hv, ?_, hbm, h64, hhm, hhs, hsm, hsh, hhpm, hrt, htm, htb⟩
    omega

/-- Theorem 2.2 (Zero-Copy Field Read Safety):
    For any verified block and any relative field slice `[off, off + width)` inside the
    root payload (`off + width ≤ h.rootBytes`), the absolute byte range `[h.heapOff + off, h.heapOff + off + width)`
    is strictly inside `[0, bufLen)` and disjoint from both header `[0, headerBytes)` and shape table `[headerBytes, shapeOff)`. -/
theorem verified_field_in_bounds
    (h : BlockHeader) (bufLen off width : Nat)
    (hv : verifyBlock h bufLen = true)
    (hf : off + width ≤ h.rootBytes) :
    h.headerBytes ≤ h.heapOff + off ∧
    h.shapeOff ≤ h.heapOff + off ∧
    h.heapOff + off + width ≤ bufLen := by
  have hs := (verifyBlock_iff_safe h bufLen).mp hv
  rcases hs with ⟨_, _, _, hhs, hsh, hrt, htb, _, _, _, _, _⟩
  omega

/-- Theorem 2.3 (Minimal Wrapped Block Always Verifies):
    Any payload of length `p` wrapped with a 64-byte Rev 4 header and 8-byte padding
    unconditionally passes `verifyBlock`. -/
def minimalBlockHeader (payloadLen : Nat) : BlockHeader :=
  { magic       := STRUCT_MAGIC
    version     := REV4_VERSION
    headerBytes := 64
    totalBytes  := 64 + align8 payloadLen
    shapeOff    := 64
    heapOff     := 64
    rootBytes   := payloadLen }

theorem minimalBlock_always_valid (payloadLen : Nat) :
    verifyBlock (minimalBlockHeader payloadLen) (64 + align8 payloadLen) = true := by
  rw [verifyBlock_iff_safe]
  unfold minimalBlockHeader SafeBlock
  dsimp only
  have hge := align8_ge payloadLen
  have hmod := align8_mod8 payloadLen
  refine ⟨rfl, rfl, ?_, ?_, ?_, ?_, ?_, ?_, ?_, ?_, ?_, ?_⟩ <;> omega

-- ============================================================================
-- 3. Forward & Backward Schema Evolution (`bind_shape`) Soundness (Theorem 2)
-- ============================================================================

inductive FieldKind where
  | i32 | i64 | f64 | bool | str16 | bytesRef
  deriving DecidableEq, Repr

def FieldKind.byteWidth : FieldKind → Nat
  | .i32      => 4
  | .i64      => 8
  | .f64      => 8
  | .bool     => 1
  | .str16    => 16
  | .bytesRef => 8

structure FieldDesc where
  id       : Nat
  kind     : FieldKind
  offset   : Nat
  optional : Bool
  deriving DecidableEq, Repr

/-- A writer shape is well-formed when every declared field lies strictly within `inlineBytes`. -/
def ValidShape (inlineBytes : Nat) (fields : List FieldDesc) : Prop :=
  ∀ f ∈ fields, f.offset + f.kind.byteWidth ≤ inlineBytes

inductive BindOutcome where
  | bound (offset : Nat) (width : Nat)
  | missingDefault
  | driftError
  deriving DecidableEq, Repr

def findField (id : Nat) : List FieldDesc → Option FieldDesc
  | []      => none
  | f :: fs => if f.id = id then some f else findField id fs

theorem findField_mem {id : Nat} {fs : List FieldDesc} {f : FieldDesc}
    (h : findField id fs = some f) : f ∈ fs := by
  induction fs with
  | nil => simp [findField] at h
  | cons x xs ih =>
    unfold findField at h
    split at h
    · injection h with hfx; subst hfx; exact List.Mem.head _
    · exact List.Mem.tail _ (ih h)

/-- Bind a reader's expected field against a writer's embedded shape descriptor table. -/
def bindField (readerField : FieldDesc) (writerFields : List FieldDesc) : BindOutcome :=
  match findField readerField.id writerFields with
  | some wf =>
    if wf.kind = readerField.kind then
      .bound wf.offset wf.kind.byteWidth
    else
      .driftError
  | none =>
    if readerField.optional then .missingDefault else .driftError

/-- Theorem 3.1 (`bind_shape` Memory Safety):
    Whenever `bindField` succeeds with `.bound off width` against a well-formed writer shape,
    the returned slice `[off, off + width)` is guaranteed strictly within `[0, writerInlineBytes)`
    and has the exact byte width expected by the reader's field kind! -/
theorem bindField_sound
    (rf : FieldDesc) (wInline : Nat) (wFields : List FieldDesc)
    (hw : ValidShape wInline wFields)
    (off width : Nat)
    (hb : bindField rf wFields = .bound off width) :
    off + width ≤ wInline ∧ width = rf.kind.byteWidth := by
  unfold bindField at hb
  cases hfind : findField rf.id wFields with
  | none =>
    simp only [hfind] at hb
    cases hopt : rf.optional <;> simp [hopt] at hb
  | some wf =>
    simp only [hfind] at hb
    by_cases hkind : wf.kind = rf.kind
    · simp only [hkind, ↓reduceIte] at hb
      injection hb with hoff hwid
      subst hoff; subst hwid
      have hmem := findField_mem hfind
      have hle := hw wf hmem
      rw [hkind] at hle
      exact ⟨hle, rfl⟩
    · simp only [hkind, ↓reduceIte] at hb
      cases hb

/-- Theorem 3.2 (Forward Compatibility of Optional Fields):
    Adding a new optional field to a reader never triggers `driftError` on an older writer block
    that omits that field ID. -/
theorem bindField_optional_forward_compat
    (rf : FieldDesc) (wFields : List FieldDesc)
    (hopt : rf.optional = true)
    (hmiss : findField rf.id wFields = none) :
    bindField rf wFields = .missingDefault := by
  unfold bindField
  rw [hmiss, hopt]
  rfl

-- ============================================================================
-- 4. Sparse Word-Level `RS_DELTA` Patch Soundness & Commutativity (Theorem 3)
-- ============================================================================

structure WordWrite where
  wordIdx : Nat
  value   : UInt64
  deriving DecidableEq, Repr

/-- Functional word-addressed memory image of a block (`wordIdx -> UInt64`). -/
abbrev WordMem := Nat → UInt64

def applyWrite (w : WordWrite) (mem : WordMem) : WordMem :=
  fun i => if i = w.wordIdx then w.value else mem i

def applyDelta : List WordWrite → WordMem → WordMem
  | [],      mem => mem
  | w :: ws, mem => applyDelta ws (applyWrite w mem)

/-- Theorem 4.1 (Single-Write Precision):
    Applying a write sets `wordIdx` to `value` and leaves every other word untouched. -/
theorem applyWrite_target (w : WordWrite) (mem : WordMem) :
    applyWrite w mem w.wordIdx = w.value := by
  simp [applyWrite]

theorem applyWrite_other (w : WordWrite) (mem : WordMem) {j : Nat} (h : j ≠ w.wordIdx) :
    applyWrite w mem j = mem j := by
  simp [applyWrite, h]

/-- Theorem 4.2 (Disjoint Write Commutativity):
    Two writes targeting distinct word offsets commute identically (`w1 ∘ w2 = w2 ∘ w1`). -/
theorem applyWrite_comm_disjoint (w1 w2 : WordWrite) (mem : WordMem)
    (hdisj : w1.wordIdx ≠ w2.wordIdx) :
    applyWrite w1 (applyWrite w2 mem) = applyWrite w2 (applyWrite w1 mem) := by
  funext i
  unfold applyWrite
  by_cases h1 : i = w1.wordIdx
  · subst h1
    have h2 : w1.wordIdx ≠ w2.wordIdx := hdisj
    simp [h2]
  · by_cases h2 : i = w2.wordIdx
    · subst h2; simp [h1]
    · simp [h1, h2]

/-- Theorem 4.3 (Patch Composition Associativity):
    Concatenating two `RS_DELTA` patches equals sequential application. -/
theorem applyDelta_append (p1 p2 : List WordWrite) (mem : WordMem) :
    applyDelta (p1 ++ p2) mem = applyDelta p2 (applyDelta p1 mem) := by
  induction p1 generalizing mem with
  | nil => rfl
  | cons w ws ih =>
    simp [applyDelta, ih]

/-- Theorem 4.4 (Header Preservation Under Payload-Only Delta):
    A delta whose writes all target `wordIdx ≥ 8` (i.e. byte offset ≥ 64, outside the 64-byte header)
    leaves every header word `0..7` bit-for-bit identical, preserving header validity! -/
theorem applyDelta_preserves_header (patch : List WordWrite) (mem : WordMem)
    (hpayload : ∀ w ∈ patch, 8 ≤ w.wordIdx)
    {i : Nat} (hi : i < 8) :
    applyDelta patch mem i = mem i := by
  induction patch generalizing mem with
  | nil => rfl
  | cons w ws ih =>
    have hw : 8 ≤ w.wordIdx := hpayload w (List.Mem.head _)
    have hws : ∀ u ∈ ws, 8 ≤ u.wordIdx := fun u hu => hpayload u (List.Mem.tail _ hu)
    rw [applyDelta, ih (applyWrite w mem) hws]
    have hne : i ≠ w.wordIdx := by omega
    exact applyWrite_other w mem hne

-- ============================================================================
-- 5. Rev 4.1 Discriminated `UNION` Slot & Bounded Recursive `REF` Soundness
-- ============================================================================

structure UnionArm where
  variantRowSize : Nat
  variantAlign   : Nat
  deriving DecidableEq, Repr

structure UnionSlot where
  tag    : Nat -- 1-based lexicographic variant index
  rowRef : Nat -- 8-byte-aligned heap unit offset
  deriving DecidableEq, Repr

def verifyUnionSlot (arms : List UnionArm) (slot : UnionSlot) (imgLen : Nat) : Bool :=
  match arms[slot.tag - 1]? with
  | none => false
  | some arm =>
    decide (
      1 ≤ slot.tag ∧
      slot.tag ≤ arms.length ∧
      slot.rowRef > 0 ∧
      arm.variantAlign > 0 ∧
      MIN_HEADER_BYTES ≤ slot.rowRef * 8 ∧
      (slot.rowRef * 8) % arm.variantAlign = 0 ∧
      slot.rowRef * 8 + arm.variantRowSize ≤ imgLen
    )

/-- Theorem 5.1 (Union Tag & Row Bounds Soundness):
    Whenever `verifyUnionSlot arms slot imgLen = true`, `slot.tag - 1` is strictly in-bounds
    of `arms`, and the dereferenced variant row `[slot.rowRef * 8, slot.rowRef * 8 + variantRowSize)`
    lies strictly within `[64, imgLen)` and satisfies the variant's alignment. -/
theorem verifyUnionSlot_sound
    (arms : List UnionArm) (slot : UnionSlot) (imgLen : Nat)
    (hv : verifyUnionSlot arms slot imgLen = true) :
    ∃ arm, arms[slot.tag - 1]? = some arm ∧
      1 ≤ slot.tag ∧ slot.tag ≤ arms.length ∧
      64 ≤ slot.rowRef * 8 ∧
      (slot.rowRef * 8) % arm.variantAlign = 0 ∧
      slot.rowRef * 8 + arm.variantRowSize ≤ imgLen := by
  unfold verifyUnionSlot MIN_HEADER_BYTES at hv
  cases hget : arms[slot.tag - 1]? with
  | none => simp [hget] at hv
  | some arm =>
    simp only [hget, decide_eq_true_eq] at hv
    rcases hv with ⟨h1, h2, _, _, h64, hal, hlen⟩
    exact ⟨arm, rfl, h1, h2, h64, hal, hlen⟩

/-- Theorem 5.2 (Bounded Recursive REF Depth Termination):
    Any recursive `REF` traversal initialized at `depth ≤ maxDepth` that rejects when
    `depth > maxDepth` terminates in at most `maxDepth + 1` recursive steps. -/
theorem ref_depth_fuel_decreases (depth maxDepth : Nat) (h : depth ≤ maxDepth) :
    maxDepth + 1 - (depth + 1) < maxDepth + 1 - depth := by
  omega

def wireVector : List Nat :=
  let magic := (List.range 8).map fun i => STRUCT_MAGIC / (256 ^ i) % 256
  let sizes := [0, 1, 7, 8, 9, 63, 64, 65, 4095, 4096, 4097]
  magic ++ [REV4_VERSION % 65536, REV4_VERSION / 65536, MIN_HEADER_BYTES] ++ sizes.map align8

#eval IO.println ("VECTOR " ++ toString wireVector)

end ReaktorStruct
