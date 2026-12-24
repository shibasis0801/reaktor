package dev.shibasis.reaktor.remote.contract

import dev.shibasis.reaktor.remote.protocol.ServiceContract

/** Binding for pre-encoded payloads. Regenerate the descriptor section with sdk/generate.py. */
object GeneratedBinding {
// BEGIN RFD1
    const val ServiceHash: ULong = 0xf28e90691cccd775uL
    const val ContractHash: ULong = 0xbc83468f523923aauL
    const val Op_echo: UInt = 0x05abc90fu
    const val Op_timed: UInt = 0x2c49abb9u
    const val Op_Ze7Za9Zba: UInt = 0x76c57594u
    const val Op_watch: UInt = 0x7bd149adu
    val descriptor = ServiceDescriptor.parse(buildString {
        appendLine("RFD1\twire.probe\t3")
        append("05abc90f\techo\tCall\t52535452/5253545200000001\t52535452/5253545200000001\tReadOnly\tNo")
        appendLine("ne\t0000000000000000")
        append("2c49abb9\ttimed\tCall\t52535452/5253545200000001\t52535452/5253545200000001\tReadOnly\tN")
        appendLine("one\t0000000000000001")
        append("76c57594\t\u7a7a\tCall\t52535452/5253545200000001\t52535452/5253545200000001\tReadOnly\t")
        appendLine("None\t0000000000000000")
        append("7bd149ad\twatch\tStream\t52535452/5253545200000001\t52535452/5253545200000001\tReadOnly")
        appendLine("\tNone\t0000000000000004")
    })
// END RFD1

    fun bind(peer: ServiceContract, limit: Int): UnaryBinding = descriptor.bind(peer, limit)
}
