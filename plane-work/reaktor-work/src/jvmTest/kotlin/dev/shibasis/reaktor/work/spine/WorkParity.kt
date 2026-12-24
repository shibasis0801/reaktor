package dev.shibasis.reaktor.work.spine

import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.work.run.RunState
import java.io.File

fun main(args: Array<String>) {
    require(args.size == 2) { "Expected <input> <output> paths" }
    val kotlin = WorkSpine.select(WorkKernelBackend.PureKotlin)
    val native = WorkSpine.select(WorkKernelBackend.NativeCpp)
    check(WorkSpine.select(WorkKernelBackend.Auto).backend == WorkKernelBackend.NativeCpp)
    val outputLines = mutableListOf<String>()
    File(args[0]).useLines { lines ->
        lines.filter(String::isNotEmpty).forEach { line ->
            val expected = evaluateWorkLine(kotlin, line)
            val actual = evaluateWorkLine(native, line)
            check(actual == expected) {
                "JVM FFM disagreed with PureKotlin on '$line': native=$actual kotlin=$expected"
            }
            outputLines += expected
        }
    }
    File(args[1]).writeText(outputLines.joinToString("\n") + "\n")
}

private fun evaluateWorkLine(spine: WorkSpine, line: String): String {
    val parts = line.split('\t')
    return when (parts.firstOrNull()) {
        "backoff" -> spine.backoffMs(parts[1].toInt()).toString()

        "cursor" -> spine.cursorPhase(parts[1].toLong(), parts[2].toLong(), parts[3].toLong()).wireCode.toString()

        "adopt" -> spine.resolveAdoption(
            AdoptionInput(
                workflowInstalled = parts[1].toInt() != 0,
                exactMatchesTarget = parts[2].toInt() != 0,
                exactMatchesPinned = parts[3].toInt() != 0,
                hasInflightStep = parts[4].toInt() != 0,
                migrationMatchesAndFits = parts[5].toInt() != 0,
                compatibleMatchesAndFits = parts[6].toInt() != 0,
            ),
        ).wireCode.toString()

        "ekey" -> spine.computeEffectKey(
            EffectKeyInput(
                scopeKey = parts[1].hexToByteArray().decodeToString(),
                runId = parts[2].hexToByteArray().decodeToString(),
                stepPath = parts[3].hexToByteArray().decodeToString(),
                effectPathOverride = parts[4].takeUnless { it == "-" }?.hexToByteArray()?.decodeToString(),
                effectEpoch = parts[5].toLong(),
                action = if (parts[6].toInt() == 0) EffectKind.Forward else EffectKind.Undo,
            ),
        )

        "reduce" -> evaluateReduceLine(spine, parts)

        "undo" -> spine.reverseUndo(parseSteps(parts[1])).toString()

        else -> error("Unknown work parity command: ${parts.firstOrNull()}")
    }
}

private fun optionalTime(text: String): Long? = text.takeUnless { it == "-" }?.toLong()

private fun parseSteps(text: String): List<StepInput> = text.takeUnless { it == "-" }?.split(';').orEmpty().map {
    val fields = it.split(',')
    StepInput(
        state = StepState.entries[fields[0].toInt()],
        attempt = fields[1].toInt(),
        undoAttempt = fields[2].toInt(),
        flags = fields[3].toInt(),
        fence = fields[4].toLong(),
        leaseUntilMs = optionalTime(fields[5]),
        dueAtMs = optionalTime(fields[6]),
        endedAtMs = optionalTime(fields[7]),
        leaseDurationMs = fields[8].toLong(),
    )
}

private fun evaluateReduceLine(spine: WorkSpine, parts: List<String>): String = render(
    spine.reduce(
        ReduceInput(
            runState = RunState.entries[parts[1].toInt()],
            event = WorkEventKind.entries[parts[2].toInt()],
            eventStepIndex = parts[3].toInt(),
            flags = parts[4].toInt(),
            capacity = parts[5].toInt(),
            nowMs = parts[6].toLong(),
            eventFence = optionalTime(parts[7]),
            steps = parseSteps(parts[8]),
        ),
    ),
)

private fun render(out: ReduceOutput): String {
    val status = listOf(
        out.nextRunState.ordinal, out.commandsMask, out.claimedStepIndex, out.undoingStepIndex,
        out.nextWakeMs ?: "-", out.targetStepNextState.ordinal, out.targetStepNextAttempt, out.nextRunFlags,
    ).joinToString(":")
    val claims = out.claimedStepIndices.toSet()
    val next = out.nextSteps.mapIndexed { index, step ->
        val commands = when (index) {
            in claims -> WorkSpec.CMD_CLAIM_STEP
            out.undoingStepIndex -> WorkSpec.CMD_START_UNDO
            else -> WorkSpec.CMD_NONE
        }
        listOf(
            step.state.ordinal, step.attempt, step.undoAttempt, step.flags, step.fence,
            step.leaseUntilMs ?: "-", step.dueAtMs ?: "-", step.endedAtMs ?: "-", step.leaseDurationMs, commands,
        ).joinToString(",")
    }.joinToString(";")
    return "$status|$next"
}
