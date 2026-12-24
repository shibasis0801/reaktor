package dev.shibasis.reaktor.ffi.tier3

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import java.io.EOFException
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Proof framing shared with the native loopback listener. */
internal object NativeNetHello {
    const val KEY_BYTES = 32
    const val TIMEOUT_MILLIS = 2_000
    private const val NONCE_BYTES = 32
    private const val MAC_BYTES = 32
    private const val CHALLENGE: Byte = 1
    private const val CLIENT_PROOF: Byte = 2
    private const val SERVER_PROOF: Byte = 3
    private val magic = "RFT1".encodeToByteArray()
    private val random = SecureRandom()

    fun authenticate(socket: Socket, key: ByteArray) {
        require(key.size == KEY_BYTES)
        val deadline = System.nanoTime() + TIMEOUT_MILLIS * 1_000_000L
        val server = read(socket, CHALLENGE, NONCE_BYTES, deadline)
        val client = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val proof = magic + CLIENT_PROOF + client + mac(key, CLIENT_PROOF, server, client)
        socket.getOutputStream().write(header(proof.size) + proof)
        val answer = read(socket, SERVER_PROOF, MAC_BYTES, deadline)
        if (!MessageDigest.isEqual(mac(key, SERVER_PROOF, server, client), answer)) {
            throw IOException("Native RFFI server proof did not match")
        }
        socket.soTimeout = 0
    }

    private fun read(socket: Socket, stage: Byte, size: Int, deadline: Long): ByteArray {
        val prefix = magic + stage
        val expected = header(prefix.size + size) + prefix
        if (!readExactly(socket, expected.size, deadline).contentEquals(expected)) {
            throw IOException("Invalid native RFFI HELLO")
        }
        return readExactly(socket, size, deadline)
    }

    private fun readExactly(socket: Socket, size: Int, deadline: Long): ByteArray {
        val input = socket.getInputStream()
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw SocketTimeoutException("Native RFFI HELLO deadline exceeded")
            socket.soTimeout = ((remaining + 999_999) / 1_000_000).toInt()
            val count = input.read(bytes, offset, size - offset)
            if (count < 0) throw EOFException("Native RFFI HELLO ended early")
            offset += count
        }
        return bytes
    }

    private fun header(size: Int): ByteArray = ByteArray(RffiProtocol.HEADER_BYTES).also {
        RffiProtocol.writeHeader(it, 0, RffiProtocol.KIND_HANDSHAKE, 0, 0, 0, size)
    }

    private fun mac(key: ByteArray, role: Byte, server: ByteArray, client: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, algorithm))
            update(magic)
            update(role)
            update(server)
            doFinal(client)
        }
}
