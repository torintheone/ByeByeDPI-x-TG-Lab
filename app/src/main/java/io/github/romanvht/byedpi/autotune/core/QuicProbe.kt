package io.github.romanvht.byedpi.autotune.core

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * First packet of a QUIC version 1 connection (RFC 9000, RFC 9001). It holds a real ClientHello with
 * the server name, so a filter sees what it sees from an app. Only the first answer is of interest,
 * so the handshake is never finished.
 */
object QuicInitial {
    const val CID_SIZE = 8
    private const val SIZE = 1250
    private const val TAG = 16
    private val SALT = hex("38762cf7f55934b34d179ae6a4c80cadccbb7f0a")

    class Keys(val key: ByteArray, val iv: ByteArray, val hp: ByteArray)

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    /** HKDF-Expand-Label. One block is enough for every length used here. */
    private fun expand(secret: ByteArray, label: String, length: Int): ByteArray {
        val name = "tls13 $label".toByteArray(Charsets.US_ASCII)
        return hmac(secret, byteArrayOf(0, length.toByte(), name.size.toByte()) + name + byteArrayOf(0, 1)).copyOf(length)
    }

    fun clientKeys(destination: ByteArray): Keys {
        val secret = expand(hmac(SALT, destination), "client in", 32)
        return Keys(expand(secret, "quic key", 16), expand(secret, "quic iv", 12), expand(secret, "quic hp", 16))
    }

    /** [header] ends with a packet number of four bytes, which is zero or small. */
    fun protect(keys: Keys, header: ByteArray, payload: ByteArray): ByteArray {
        val nonce = keys.iv.copyOf()
        for (i in 0 until 4) nonce[8 + i] = (nonce[8 + i].toInt() xor header[header.size - 4 + i].toInt()).toByte()
        val sealed = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.key, "AES"), GCMParameterSpec(TAG * 8, nonce))
            updateAAD(header)
            doFinal(payload)
        }
        // The packet number takes four bytes, so the sample starts with the sealed part.
        val mask = Cipher.getInstance("AES/ECB/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.hp, "AES"))
            doFinal(sealed.copyOf(16))
        }
        val open = header.copyOf()
        open[0] = (open[0].toInt() xor (mask[0].toInt() and 0x0f)).toByte()
        for (i in 0 until 4) open[open.size - 4 + i] = (open[open.size - 4 + i].toInt() xor mask[1 + i].toInt()).toByte()
        return open + sealed
    }

    fun build(host: String, destination: ByteArray, source: ByteArray, random: SecureRandom = SecureRandom()): ByteArray {
        val hello = clientHello(host, source, random)
        val head = bytes {
            write(0xc3)
            write(byteArrayOf(0, 0, 0, 1))
            write(destination.size); write(destination)
            write(source.size); write(source)
            write(0)
        }
        val rest = SIZE - head.size - 2
        val header = head + byteArrayOf((0x40 or (rest shr 8)).toByte(), rest.toByte(), 0, 0, 0, 0)
        val crypto = byteArrayOf(6, 0, (0x40 or (hello.size shr 8)).toByte(), hello.size.toByte()) + hello
        return protect(clientKeys(destination), header, crypto.copyOf(rest - 4 - TAG))
    }

    private fun clientHello(host: String, source: ByteArray, random: SecureRandom): ByteArray {
        fun random(size: Int) = ByteArray(size).also(random::nextBytes)
        fun ByteArrayOutputStream.short(value: Int) { write(value shr 8); write(value) }
        fun sized(data: ByteArray) = bytes { short(data.size); write(data) }
        fun ByteArrayOutputStream.extension(type: Int, data: ByteArray) { short(type); write(sized(data)) }
        val name = host.toByteArray(Charsets.US_ASCII)
        val extensions = bytes {
            extension(0, sized(byteArrayOf(0) + sized(name)))
            extension(10, sized(hex("001d0017")))
            extension(13, sized(hex("0403080404010503080505010806060102 01".replace(" ", ""))))
            extension(16, sized(byteArrayOf(2) + "h3".toByteArray(Charsets.US_ASCII)))
            extension(43, hex("020304"))
            extension(45, hex("0101"))
            // Any 32 bytes are a valid X25519 key. The shared secret is never needed.
            extension(51, sized(hex("001d") + sized(random(32))))
            // Idle timeout, limits for data and streams, and the source connection ID.
            extension(57, hex("01048000753004048010000005048004000006048004000007048004000008024064090240 64".replace(" ", "")) +
                    byteArrayOf(0x0f, source.size.toByte()) + source)
        }
        val body = bytes {
            write(hex("0303")); write(random(32))
            write(0)
            write(sized(hex("130113021303")))
            write(byteArrayOf(1, 0))
            write(sized(extensions))
        }
        return byteArrayOf(1, 0, (body.size shr 8).toByte(), body.size.toByte()) + body
    }

    /** A version 1 packet with a long header, addressed to our connection ID. */
    fun isAnswer(packet: ByteArray, size: Int, source: ByteArray): Boolean =
        size > 6 + source.size && packet[0].toInt() and 0x80 != 0 &&
                packet.copyOfRange(1, 5).contentEquals(byteArrayOf(0, 0, 0, 1)) &&
                packet[5].toInt() == source.size && packet.copyOfRange(6, 6 + source.size).contentEquals(source)

    private inline fun bytes(write: ByteArrayOutputStream.() -> Unit) = ByteArrayOutputStream().apply(write).toByteArray()
}

/** Sends the packet through the UDP relay of the local SOCKS5 port. */
internal class QuicProbe(private val timeoutMs: Int) {
    fun run(address: InetAddress, port: Int, host: String, proxyPort: Int, use: (AutoCloseable) -> Unit): Verdict {
        val local = InetAddress.getByName("127.0.0.1")
        Socket().use { control ->
            use(control)
            val relay = try {
                control.connect(InetSocketAddress(local, proxyPort), 1_000)
                control.soTimeout = timeoutMs
                val input = DataInputStream(control.getInputStream())
                control.getOutputStream().write(byteArrayOf(5, 1, 0))
                if (input.readUnsignedShort() != 0x0500) return Verdict.LOCAL_PROXY_ERROR
                control.getOutputStream().write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                val head = ByteArray(4).also(input::readFully)
                if (head[1].toInt() != 0) return Verdict.CONNECT_FAILED
                input.readFully(ByteArray(if (head[3].toInt() == 4) 16 else 4))
                input.readUnsignedShort()
            } catch (_: IOException) {
                return Verdict.LOCAL_PROXY_ERROR
            }
            DatagramSocket(InetSocketAddress(local, 0)).use { socket ->
                use(socket)
                socket.connect(local, relay)
                val random = SecureRandom()
                val source = ByteArray(QuicInitial.CID_SIZE).also(random::nextBytes)
                val packet = QuicInitial.build(host, ByteArray(QuicInitial.CID_SIZE).also(random::nextBytes), source)
                val raw = address.address
                val data = byteArrayOf(0, 0, 0, if (raw.size == 4) 1 else 4) + raw + byteArrayOf((port shr 8).toByte(), port.toByte()) + packet
                val buffer = ByteArray(2048)
                try {
                    // A lost packet is sent once more, as real clients do.
                    repeat(ATTEMPTS) {
                        socket.send(DatagramPacket(data, data.size))
                        val deadline = System.nanoTime() + timeoutMs * 1_000_000L / ATTEMPTS
                        while (true) {
                            val left = (deadline - System.nanoTime()) / 1_000_000
                            if (left <= 0) break
                            socket.soTimeout = left.toInt()
                            val answer = DatagramPacket(buffer, buffer.size)
                            try {
                                socket.receive(answer)
                            } catch (_: SocketTimeoutException) {
                                break
                            }
                            val offset = if (answer.length > 4 && buffer[3].toInt() == 4) 22 else 10
                            if (answer.length <= offset) continue
                            val body = buffer.copyOfRange(offset, answer.length)
                            if (QuicInitial.isAnswer(body, body.size, source)) return Verdict.REACHABLE
                        }
                    }
                } catch (_: IOException) {
                    return Verdict.CONNECTION_LOST
                }
                return Verdict.TIMEOUT
            }
        }
    }

    private companion object {
        const val ATTEMPTS = 2
    }
}
