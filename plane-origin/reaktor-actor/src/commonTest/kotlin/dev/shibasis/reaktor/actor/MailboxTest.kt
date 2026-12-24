package dev.shibasis.reaktor.actor

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class MailboxTest {
    private sealed interface CounterCommand {
        data class Add(val delta: Int) : CounterCommand
        data class Read(val reply: CompletableDeferred<Int>) : CounterCommand
    }

    @Test
    fun mailboxSerializesConcurrentSendsAndRepliesViaAsk() = runTest {
        var total = 0
        val mailbox = Mailbox<CounterCommand>(backgroundScope) { command ->
            when (command) {
                is CounterCommand.Add -> total += command.delta
                is CounterCommand.Read -> command.reply.complete(total)
            }
        }

        val jobs = (1..50).map {
            launch { mailbox.send(CounterCommand.Add(1)) }
        }
        jobs.forEach { it.join() }

        val snapshot = mailbox.ask { reply -> CounterCommand.Read(reply) }
        assertEquals(50, snapshot)
        mailbox.close()
    }
}
