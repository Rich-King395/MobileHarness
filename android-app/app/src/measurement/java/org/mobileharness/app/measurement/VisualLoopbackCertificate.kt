package org.mobileharness.app.measurement

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.security.auth.x500.X500Principal

/** A disposable, in-RAM test identity. No private-key encoding or keystore file is produced. */
internal data class VisualLoopbackIdentity(val privateKey: PrivateKey, val certificate: X509Certificate)

/** Minimal project-authored DER writer for one fixed self-signed RSA server certificate. */
internal object VisualLoopbackCertificate {
    fun create(): VisualLoopbackIdentity {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val algorithm = sequence(oid(1, 2, 840, 113549, 1, 1, 11), node(0x05, byteArrayOf()))
        val name = X500Principal("CN=MobileHarness synthetic loopback").encoded
        val extensions = sequence(
            extension(intArrayOf(2, 5, 29, 19), sequence()),
            extension(intArrayOf(2, 5, 29, 17), sequence(
                node(0x87, byteArrayOf(127, 0, 0, 1)),
                node(0x82, "localhost".toByteArray(Charsets.US_ASCII)),
            )),
            extension(intArrayOf(2, 5, 29, 37), sequence(oid(1, 3, 6, 1, 5, 5, 7, 3, 1))),
        )
        val tbs = sequence(
            node(0xa0, node(0x02, byteArrayOf(2))),
            node(0x02, byteArrayOf(1)), algorithm, name,
            sequence(node(0x17, "200101000000Z".toByteArray(Charsets.US_ASCII)),
                node(0x17, "400101000000Z".toByteArray(Charsets.US_ASCII))),
            name, pair.public.encoded, node(0xa3, extensions),
        )
        val signature = Signature.getInstance("SHA256withRSA").run { initSign(pair.private); update(tbs); sign() }
        val der = sequence(tbs, algorithm, node(0x03, byteArrayOf(0) + signature))
        return try {
            val certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
            certificate.verify(pair.public)
            VisualLoopbackIdentity(pair.private, certificate)
        } finally { signature.fill(0); der.fill(0); tbs.fill(0) }
    }

    private fun extension(arcs: IntArray, value: ByteArray) = sequence(oid(*arcs), node(0x04, value))
    private fun sequence(vararg contents: ByteArray) = node(0x30, *contents)
    private fun node(tag: Int, vararg contents: ByteArray): ByteArray {
        val size = contents.sumOf { it.size }
        val output = ByteArrayOutputStream(size + 6)
        output.write(tag)
        if (size < 128) output.write(size) else {
            val count = when { size <= 255 -> 1; size <= 65_535 -> 2; else -> 3 }
            output.write(0x80 or count)
            for (shift in count - 1 downTo 0) output.write(size ushr (shift * 8))
        }
        contents.forEach { output.write(it) }
        return output.toByteArray()
    }

    private fun oid(vararg arcs: Int): ByteArray {
        require(arcs.size >= 2 && arcs[0] in 0..2 && arcs[1] >= 0)
        val output = ByteArrayOutputStream()
        fun arc(value: Int) {
            require(value >= 0)
            var groups = 1; var next = value ushr 7
            while (next > 0) { groups++; next = next ushr 7 }
            for (shift in groups - 1 downTo 0)
                output.write(((value ushr (shift * 7)) and 0x7f) or if (shift > 0) 0x80 else 0)
        }
        arc(arcs[0] * 40 + arcs[1]); arcs.drop(2).forEach(::arc)
        return node(0x06, output.toByteArray())
    }
}
