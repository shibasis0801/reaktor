--------------------------- MODULE SeqlockStripe ---------------------------
(*
 * Formal TLA+ specification of reaktor-struct Rev 4 4 KiB Striped Seqlock
 * Concurrency Protocol (SharedBlock multi-process reader/writer safety).
 *
 * A single writer increments seq to odd before updating multi-word fields
 * (wordA, wordB), then increments seq to even on commit. Concurrent readers
 * sample seq1 (rejecting odd), read (wordA, wordB), sample seq2, and commit
 * iff seq1 == seq2. Proves LinearizableSnapshot: NO committed reader ever
 * observes torn state (wordA /= wordB).
 *)
EXTENDS Naturals

CONSTANTS
    Readers,       \* Set of concurrent reader processes (e.g. {"r1", "r2"})
    MaxWrites      \* Bound on writer commits (e.g. 3)

VARIABLES
    seq,           \* Seqlock version counter (even = stable, odd = writing)
    wordA,         \* First word of multi-word @Struct record
    wordB,         \* Second word of multi-word @Struct record
    writesDone,    \* Number of completed writes
    writerPC,      \* Writer phase
    rPC,           \* [Readers -> phase]
    rSeq1,         \* [Readers -> Nat]
    rValA,         \* [Readers -> Nat]
    rValB,         \* [Readers -> Nat]
    rCommitted     \* [Readers -> BOOLEAN]

vars == <<seq, wordA, wordB, writesDone, writerPC, rPC, rSeq1, rValA, rValB, rCommitted>>

Init ==
    /\ seq = 0
    /\ wordA = 0
    /\ wordB = 0
    /\ writesDone = 0
    /\ writerPC = "idle"
    /\ rPC = [r \in Readers |-> "start"]
    /\ rSeq1 = [r \in Readers |-> 0]
    /\ rValA = [r \in Readers |-> 0]
    /\ rValB = [r \in Readers |-> 0]
    /\ rCommitted = [r \in Readers |-> FALSE]

\* Writer transitions: idle -> odd seq -> write wordA -> write wordB -> even seq
WriterBegin ==
    /\ writerPC = "idle"
    /\ writesDone < MaxWrites
    /\ seq' = seq + 1               \* Now odd!
    /\ writerPC' = "write_a"
    /\ UNCHANGED <<wordA, wordB, writesDone, rPC, rSeq1, rValA, rValB, rCommitted>>

WriterWriteA ==
    /\ writerPC = "write_a"
    /\ wordA' = writesDone + 1
    /\ writerPC' = "write_b"
    /\ UNCHANGED <<seq, wordB, writesDone, rPC, rSeq1, rValA, rValB, rCommitted>>

WriterWriteB ==
    /\ writerPC = "write_b"
    /\ wordB' = writesDone + 1
    /\ writerPC' = "commit"
    /\ UNCHANGED <<seq, wordA, writesDone, rPC, rSeq1, rValA, rValB, rCommitted>>

WriterCommit ==
    /\ writerPC = "commit"
    /\ seq' = seq + 1               \* Now even!
    /\ writesDone' = writesDone + 1
    /\ writerPC' = "idle"
    /\ UNCHANGED <<wordA, wordB, rPC, rSeq1, rValA, rValB, rCommitted>>

\* Reader protocol: sample even seq1 -> load A -> load B -> verify seq2 == seq1
ReaderSample1(r) ==
    /\ rPC[r] = "start"
    /\ (seq % 2) = 0
    /\ rSeq1' = [rSeq1 EXCEPT ![r] = seq]
    /\ rCommitted' = [rCommitted EXCEPT ![r] = FALSE]
    /\ rPC' = [rPC EXCEPT ![r] = "read_a"]
    /\ UNCHANGED <<seq, wordA, wordB, writesDone, writerPC, rValA, rValB>>

ReaderReadA(r) ==
    /\ rPC[r] = "read_a"
    /\ rValA' = [rValA EXCEPT ![r] = wordA]
    /\ rPC' = [rPC EXCEPT ![r] = "read_b"]
    /\ UNCHANGED <<seq, wordA, wordB, writesDone, writerPC, rSeq1, rValB, rCommitted>>

ReaderReadB(r) ==
    /\ rPC[r] = "read_b"
    /\ rValB' = [rValB EXCEPT ![r] = wordB]
    /\ rPC' = [rPC EXCEPT ![r] = "validate"]
    /\ UNCHANGED <<seq, wordA, wordB, writesDone, writerPC, rSeq1, rValA, rCommitted>>

ReaderValidate(r) ==
    /\ rPC[r] = "validate"
    /\ IF seq = rSeq1[r]
       THEN /\ rCommitted' = [rCommitted EXCEPT ![r] = TRUE]
            /\ rPC' = [rPC EXCEPT ![r] = "done"]
       ELSE \* Writer raced! Retry cleanly without returning torn data
            /\ rCommitted' = [rCommitted EXCEPT ![r] = FALSE]
            /\ rPC' = [rPC EXCEPT ![r] = "start"]
    /\ UNCHANGED <<seq, wordA, wordB, writesDone, writerPC, rSeq1, rValA, rValB>>

Terminated ==
    /\ writesDone = MaxWrites
    /\ writerPC = "idle"
    /\ \A r \in Readers : rPC[r] = "done"
    /\ UNCHANGED vars

Next ==
    \/ WriterBegin
    \/ WriterWriteA
    \/ WriterWriteB
    \/ WriterCommit
    \/ (\E r \in Readers :
           ReaderSample1(r)
        \/ ReaderReadA(r)
        \/ ReaderReadB(r)
        \/ ReaderValidate(r))
    \/ Terminated

Spec == Init /\ [][Next]_vars /\ WF_vars(Next)

\* ---- SAFETY INVARIANT: ZERO TORN READS ----
TypeOK ==
    /\ seq \in 0..(2 * MaxWrites)
    /\ wordA \in 0..MaxWrites
    /\ wordB \in 0..MaxWrites
    /\ writesDone \in 0..MaxWrites

LinearizableSnapshot ==
    \A r \in Readers :
        rCommitted[r] => (rValA[r] = rValB[r])

=============================================================================
