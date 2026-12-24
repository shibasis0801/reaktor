---- MODULE CommercialSettlement ----
EXTENDS Naturals, FiniteSets, Sequences

CONSTANTS
    Clients,
    Workers,
    Arbiter,
    FallbackArbiter,
    Milestones,
    AssistanceConditions,
    MaxRevisions,
    MaxTime,
    DeliverBy,
    ReviewWindow,
    PaymentWindow,
    DisputeWindow,
    MilestoneAmount

ASSUME
    /\ Clients \cap Workers = {}
    /\ Arbiter \notin Clients \cup Workers
    /\ FallbackArbiter \notin Clients \cup Workers
    /\ Arbiter # FallbackArbiter
    /\ MaxRevisions >= 1
    /\ MilestoneAmount > 0

WorkStates == {
    "Proposed", "Agreed", "Active", "Delivered", "InReview",
    "RevisionRequested", "Accepted", "Discharged", "Disputed", "Resolved"
}

FundingStates == {
    "Unfunded", "Authorized", "Reserved", "Releasable", "Released",
    "Refundable", "Refunded", "Disputed", "Allocated"
}

TransferStates == {
    "Unsubmitted", "Submitted", "Pending", "Confirmed", "Reconciled", "Failed", "Reversed"
}

PaymentStates == {"Conditional", "Active", "Discharged", "Violated", "Released"}

VARIABLES
    now,
    workState,
    fundingState,
    transferState,
    paymentState,
    deliveryRev,
    rejectedRev,
    revisionCount,
    deliveredAt,
    acceptedAt,
    disputeAt,
    funded,
    held,
    paid,
    refunded,
    costs,
    disposed,
    reversedVisible,
    appliedEvents,
    assistanceMode

vars == <<
    now, workState, fundingState, transferState, paymentState,
    deliveryRev, rejectedRev, revisionCount, deliveredAt, acceptedAt, disputeAt,
    funded, held, paid, refunded, costs, disposed, reversedVisible,
    appliedEvents, assistanceMode
>>

Init ==
    /\ now = 0
    /\ workState = [m \in Milestones |-> "Proposed"]
    /\ fundingState = [m \in Milestones |-> "Unfunded"]
    /\ transferState = [m \in Milestones |-> "Unsubmitted"]
    /\ paymentState = [m \in Milestones |-> "Conditional"]
    /\ deliveryRev = [m \in Milestones |-> 0]
    /\ rejectedRev = [m \in Milestones |-> 0]
    /\ revisionCount = [m \in Milestones |-> 0]
    /\ deliveredAt = [m \in Milestones |-> 0]
    /\ acceptedAt = [m \in Milestones |-> 0]
    /\ disputeAt = [m \in Milestones |-> 0]
    /\ funded = [m \in Milestones |-> 0]
    /\ held = [m \in Milestones |-> 0]
    /\ paid = [m \in Milestones |-> 0]
    /\ refunded = [m \in Milestones |-> 0]
    /\ costs = [m \in Milestones |-> 0]
    /\ disposed = [m \in Milestones |-> FALSE]
    /\ reversedVisible = [m \in Milestones |-> FALSE]
    /\ appliedEvents = {}
    /\ assistanceMode = [m \in Milestones |-> CHOOSE a \in AssistanceConditions : TRUE]

AgreeAndStart(m, a) ==
    /\ workState[m] = "Proposed"
    /\ a \in AssistanceConditions
    /\ workState' = [workState EXCEPT ![m] = "Active"]
    /\ assistanceMode' = [assistanceMode EXCEPT ![m] = a]
    /\ UNCHANGED <<
        now, fundingState, transferState, paymentState,
        deliveryRev, rejectedRev, revisionCount, deliveredAt, acceptedAt, disputeAt,
        funded, held, paid, refunded, costs, disposed, reversedVisible, appliedEvents
       >>

AuthorizeAndReserveFunding(m) ==
    /\ fundingState[m] = "Unfunded"
    /\ fundingState' = [fundingState EXCEPT ![m] = "Reserved"]
    /\ funded' = [funded EXCEPT ![m] = MilestoneAmount]
    /\ held' = [held EXCEPT ![m] = MilestoneAmount]
    /\ appliedEvents' = appliedEvents \cup {<<m, "fund">>}
    /\ UNCHANGED <<
        now, workState, transferState, paymentState,
        deliveryRev, rejectedRev, revisionCount, deliveredAt, acceptedAt, disputeAt,
        paid, refunded, costs, disposed, reversedVisible, assistanceMode
       >>

QualifyingDeliver(m) ==
    /\ workState[m] = "Active"
    /\ fundingState[m] = "Reserved"
    /\ now <= DeliverBy
    /\ deliveryRev[m] < MaxRevisions
    /\ workState' = [workState EXCEPT ![m] = "InReview"]
    /\ deliveryRev' = [deliveryRev EXCEPT ![m] = @ + 1]
    /\ deliveredAt' = [deliveredAt EXCEPT ![m] = now]
    /\ UNCHANGED <<
        now, fundingState, transferState, paymentState,
        rejectedRev, revisionCount, acceptedAt, disputeAt,
        funded, held, paid, refunded, costs, disposed, reversedVisible, appliedEvents, assistanceMode
       >>

RejectWithDefect(m) ==
    /\ workState[m] = "InReview"
    /\ deliveryRev[m] > rejectedRev[m]
    /\ IF revisionCount[m] + 1 > MaxRevisions THEN
        /\ workState' = [workState EXCEPT ![m] = "Disputed"]
        /\ fundingState' = [fundingState EXCEPT ![m] = "Disputed"]
        /\ disputeAt' = [disputeAt EXCEPT ![m] = now]
       ELSE
        /\ workState' = [workState EXCEPT ![m] = "Active"]
        /\ UNCHANGED <<fundingState, disputeAt>>
    /\ rejectedRev' = [rejectedRev EXCEPT ![m] = deliveryRev[m]]
    /\ revisionCount' = [revisionCount EXCEPT ![m] = @ + 1]
    /\ UNCHANGED <<
        now, transferState, paymentState, deliveryRev, deliveredAt, acceptedAt,
        funded, held, paid, refunded, costs, disposed, reversedVisible, appliedEvents, assistanceMode
       >>

AcceptWork(m) ==
    /\ workState[m] = "InReview"
    /\ fundingState[m] = "Reserved"
    /\ workState' = [workState EXCEPT ![m] = "Accepted"]
    /\ fundingState' = [fundingState EXCEPT ![m] = "Releasable"]
    /\ paymentState' = [paymentState EXCEPT ![m] = "Active"]
    /\ acceptedAt' = [acceptedAt EXCEPT ![m] = now]
    /\ UNCHANGED <<
        now, transferState, deliveryRev, rejectedRev, revisionCount, deliveredAt, disputeAt,
        funded, held, paid, refunded, costs, disposed, reversedVisible, appliedEvents, assistanceMode
       >>

EscalateLapsedReview(m) ==
    /\ workState[m] = "InReview"
    /\ now > deliveredAt[m] + ReviewWindow
    /\ workState' = [workState EXCEPT ![m] = "Disputed"]
    /\ fundingState' = [fundingState EXCEPT ![m] = "Disputed"]
    /\ disputeAt' = [disputeAt EXCEPT ![m] = now]
    /\ UNCHANGED <<
        now, transferState, paymentState, deliveryRev, rejectedRev, revisionCount,
        deliveredAt, acceptedAt, funded, held, paid, refunded, costs, disposed,
        reversedVisible, appliedEvents, assistanceMode
       >>

ResolveDisputeAward(m) ==
    /\ workState[m] = "Disputed"
    /\ fundingState[m] = "Disputed"
    /\ ~disposed[m]
    /\ workState' = [workState EXCEPT ![m] = "Resolved"]
    /\ fundingState' = [fundingState EXCEPT ![m] = "Releasable"]
    /\ paymentState' = [paymentState EXCEPT ![m] = "Active"]
    /\ acceptedAt' = [acceptedAt EXCEPT ![m] = now]
    /\ UNCHANGED <<
        now, transferState, deliveryRev, rejectedRev, revisionCount, deliveredAt, disputeAt,
        funded, held, paid, refunded, costs, disposed, reversedVisible, appliedEvents, assistanceMode
       >>

SubmitTransfer(m) ==
    /\ fundingState[m] = "Releasable"
    /\ transferState[m] = "Unsubmitted"
    /\ ~disposed[m]
    /\ held[m] > 0
    /\ transferState' = [transferState EXCEPT ![m] = "Pending"]
    /\ appliedEvents' = appliedEvents \cup {<<m, "submit">>}
    /\ UNCHANGED <<
        now, workState, fundingState, paymentState, deliveryRev, rejectedRev, revisionCount,
        deliveredAt, acceptedAt, disputeAt, funded, held, paid, refunded, costs, disposed,
        reversedVisible, assistanceMode
       >>

ConfirmTransfer(m) ==
    /\ transferState[m] = "Pending"
    /\ ~disposed[m]
    /\ <<m, "confirm">> \notin appliedEvents
    /\ transferState' = [transferState EXCEPT ![m] = "Confirmed"]
    /\ fundingState' = [fundingState EXCEPT ![m] = "Released"]
    /\ workState' = [workState EXCEPT ![m] = IF @ = "Accepted" THEN "Discharged" ELSE @]
    /\ paymentState' = [paymentState EXCEPT ![m] = "Discharged"]
    /\ paid' = [paid EXCEPT ![m] = held[m]]
    /\ held' = [held EXCEPT ![m] = 0]
    /\ disposed' = [disposed EXCEPT ![m] = TRUE]
    /\ appliedEvents' = appliedEvents \cup {<<m, "confirm">>}
    /\ UNCHANGED <<
        now, deliveryRev, rejectedRev, revisionCount, deliveredAt, acceptedAt, disputeAt,
        funded, refunded, costs, reversedVisible, assistanceMode
       >>

DuplicateProviderEvent(m) ==
    /\ <<m, "confirm">> \in appliedEvents
    /\ UNCHANGED vars

ReconcileTransfer(m) ==
    /\ transferState[m] = "Confirmed"
    /\ transferState' = [transferState EXCEPT ![m] = "Reconciled"]
    /\ UNCHANGED <<
        now, workState, fundingState, paymentState, deliveryRev, rejectedRev, revisionCount,
        deliveredAt, acceptedAt, disputeAt, funded, held, paid, refunded, costs, disposed,
        reversedVisible, appliedEvents, assistanceMode
       >>

ReverseTransfer(m) ==
    /\ transferState[m] \in {"Confirmed", "Reconciled"}
    /\ paid[m] > 0
    /\ transferState' = [transferState EXCEPT ![m] = "Reversed"]
    /\ held' = [held EXCEPT ![m] = @ + paid[m]]
    /\ paid' = [paid EXCEPT ![m] = 0]
    /\ reversedVisible' = [reversedVisible EXCEPT ![m] = TRUE]
    /\ appliedEvents' = appliedEvents \cup {<<m, "reverse">>}
    /\ UNCHANGED <<
        now, workState, fundingState, paymentState, deliveryRev, rejectedRev, revisionCount,
        deliveredAt, acceptedAt, disputeAt, funded, refunded, costs, disposed, assistanceMode
       >>

Tick ==
    /\ now < MaxTime
    /\ now' = now + 1
    /\ UNCHANGED <<
        workState, fundingState, transferState, paymentState,
        deliveryRev, rejectedRev, revisionCount, deliveredAt, acceptedAt, disputeAt,
        funded, held, paid, refunded, costs, disposed, reversedVisible, appliedEvents, assistanceMode
       >>

Next ==
    \/ Tick
    \/ \E m \in Milestones :
        \/ \E a \in AssistanceConditions : AgreeAndStart(m, a)
        \/ AuthorizeAndReserveFunding(m)
        \/ QualifyingDeliver(m)
        \/ RejectWithDefect(m)
        \/ AcceptWork(m)
        \/ EscalateLapsedReview(m)
        \/ ResolveDisputeAward(m)
        \/ SubmitTransfer(m)
        \/ ConfirmTransfer(m)
        \/ DuplicateProviderEvent(m)
        \/ ReconcileTransfer(m)
        \/ ReverseTransfer(m)

Spec == Init /\ [][Next]_vars

TypeOK ==
    /\ now \in 0..MaxTime
    /\ \A m \in Milestones :
        /\ workState[m] \in WorkStates
        /\ fundingState[m] \in FundingStates
        /\ transferState[m] \in TransferStates
        /\ paymentState[m] \in PaymentStates
        /\ assistanceMode[m] \in AssistanceConditions

\* Financial conservation: F = H + P + R + C for every milestone at every state
Conservation ==
    \A m \in Milestones :
        funded[m] = held[m] + paid[m] + refunded[m] + costs[m]

\* EC-02: Paid value never exceeds authorized funded value
NoOverTransfer ==
    \A m \in Milestones :
        /\ paid[m] <= funded[m]
        /\ held[m] >= 0
        /\ paid[m] >= 0

\* EC-01 / Track B -> Track C coupling: transfers cannot confirm without funded reservation
FundedBeforeTransfer ==
    \A m \in Milestones :
        transferState[m] \in {"Submitted", "Pending", "Confirmed", "Reconciled"} =>
            funded[m] = MilestoneAmount

\* EC-07: Timely qualifying delivery in review or dispute never causes payment violation
ReviewProtectsPayment ==
    \A m \in Milestones :
        workState[m] \in {"InReview", "Disputed"} =>
            paymentState[m] # "Violated"

\* EC-14: Reversal after confirmation or reconciliation remains permanently visible
ReversalVisibility ==
    \A m \in Milestones :
        transferState[m] = "Reversed" => reversedVisible[m] = TRUE

====
