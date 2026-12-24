---------------------------- MODULE RffiShmRing ----------------------------
(*
 * Formal TLA+ specification of reaktor-ffi Tier-2 Zero-Copy Shared-Memory SPSC
 * Ring + Adaptive Spin/Sleep Doorbell Protocol (RffiShmRing.cpp v2).
 *
 * Models the exact v2 protocol that eliminated the 4,142x JVM<->C++23 lost-wakeup
 * bug: consumer arms waitBit := TRUE, then executes a full fence and re-checks
 * tail > head BEFORE parking in OS ulock/futex; producer writes payload, advances
 * tail (release), executes seq_cst fence, and wakes consumer iff waitBit == TRUE.
 *)
EXTENDS Naturals, Sequences

CONSTANTS
    RingCap,       \* Capacity of ring buffer (e.g. 2)
    MaxMsg         \* Total messages to verify (e.g. 4)

VARIABLES
    head,          \* Consumer read cursor
    tail,          \* Producer write cursor
    ringPayload,   \* [0..(RingCap-1) -> Nat]: slot payload sequence number
    waitBit,       \* BOOLEAN: kWaitBit armed by consumer before sleeping
    prodPC,        \* Producer program counter
    consPC,        \* Consumer program counter
    nextSeq,       \* Next payload sequence to produce
    delivered      \* Sequence of payloads delivered to consumer

vars == <<head, tail, ringPayload, waitBit, prodPC, consPC, nextSeq, delivered>>

Init ==
    /\ head = 0
    /\ tail = 0
    /\ ringPayload = [i \in 0..(RingCap - 1) |-> 0]
    /\ waitBit = FALSE
    /\ prodPC = "idle"
    /\ consPC = "poll"
    /\ nextSeq = 1
    /\ delivered = <<>>

\* Producer step 1: reserve free slot & write zero-copy payload into loaned arena
ProdWritePayload ==
    /\ prodPC = "idle"
    /\ nextSeq <= MaxMsg
    /\ (tail - head) < RingCap
    /\ ringPayload' = [ringPayload EXCEPT ![tail % RingCap] = nextSeq]
    /\ prodPC' = "publish_tail"
    /\ UNCHANGED <<head, tail, waitBit, consPC, nextSeq, delivered>>

\* Producer step 2: release-store tail := tail + 1
ProdPublishTail ==
    /\ prodPC = "publish_tail"
    /\ tail' = tail + 1
    /\ nextSeq' = nextSeq + 1
    /\ prodPC' = "check_doorbell"
    /\ UNCHANGED <<head, ringPayload, waitBit, consPC, delivered>>

\* Producer step 3: seq_cst fence + check waitBit; wake OS doorbell iff armed!
ProdCheckDoorbell ==
    /\ prodPC = "check_doorbell"
    /\ IF waitBit
       THEN /\ waitBit' = FALSE
            /\ consPC' = IF consPC = "sleeping" THEN "poll" ELSE consPC
            /\ prodPC' = "idle"
       ELSE /\ prodPC' = "idle"
            /\ UNCHANGED <<waitBit, consPC>>
    /\ UNCHANGED <<head, tail, ringPayload, nextSeq, delivered>>

\* Consumer step 1a: fast poll observes tail > head -> read zero-copy payload immediately
ConsReadFast ==
    /\ consPC = "poll"
    /\ tail > head
    /\ delivered' = Append(delivered, ringPayload[head % RingCap])
    /\ head' = head + 1
    /\ UNCHANGED <<tail, ringPayload, waitBit, prodPC, consPC, nextSeq>>

\* Consumer step 1b: ring appears empty after spin -> arm kWaitBit before sleeping
ConsArmWait ==
    /\ consPC = "poll"
    /\ tail = head
    /\ waitBit' = TRUE
    /\ consPC' = "recheck"
    /\ UNCHANGED <<head, tail, ringPayload, prodPC, nextSeq, delivered>>

\* Consumer step 2: CRITICAL double-check AFTER arming kWaitBit (prevents lost wakeup!)
ConsRecheckAndSleep ==
    /\ consPC = "recheck"
    /\ IF tail > head
       THEN \* Producer published concurrently! Abort sleep, clear waitBit, go read!
            /\ waitBit' = FALSE
            /\ consPC' = "poll"
       ELSE \* Still empty and waitBit is guaranteed visible -> park in ulock/futex
            /\ consPC' = IF waitBit THEN "sleeping" ELSE "poll"
            /\ UNCHANGED waitBit
    /\ UNCHANGED <<head, tail, ringPayload, prodPC, nextSeq, delivered>>

\* Terminal state once all MaxMsg payloads are produced and delivered cleanly
Terminated ==
    /\ Len(delivered) = MaxMsg
    /\ prodPC = "idle"
    /\ UNCHANGED vars

Next ==
    \/ ProdWritePayload
    \/ ProdPublishTail
    \/ ProdCheckDoorbell
    \/ ConsReadFast
    \/ ConsArmWait
    \/ ConsRecheckAndSleep
    \/ Terminated

Spec == Init /\ [][Next]_vars /\ WF_vars(Next)

\* ---- SAFETY & LIVENESS INVARIANTS ----
TypeOK ==
    /\ head \in 0..MaxMsg
    /\ tail \in 0..MaxMsg
    /\ waitBit \in BOOLEAN
    /\ prodPC \in {"idle", "publish_tail", "check_doorbell"}
    /\ consPC \in {"poll", "recheck", "sleeping"}

\* Invariant 1: Ring never overflows or underflows
RingBounds ==
    /\ head <= tail
    /\ (tail - head) <= RingCap

\* Invariant 2: Exact FIFO order with zero torn/duplicate/dropped payloads
ExactFifoIntegrity ==
    \A i \in 1..Len(delivered) : delivered[i] = i

\* Invariant 3 (KEY!): NO LOST WAKEUP — consumer is NEVER stuck sleeping while
\* unconsumed items sit in the ring AND producer is idle (done checking doorbell)!
NoLostWakeup ==
    ~(/\ consPC = "sleeping"
      /\ tail > head
      /\ prodPC = "idle")

\* Liveness: Every produced message is eventually delivered (zero livelock/starvation)
EventuallyAllDelivered ==
    <>(Len(delivered) = MaxMsg)

=============================================================================
