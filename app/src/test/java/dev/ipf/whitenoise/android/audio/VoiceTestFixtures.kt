@file:Suppress("MagicNumber") // ISO BMFF box header layouts follow ISO/IEC 14496-12.

package dev.ipf.whitenoise.android.audio

import java.io.ByteArrayOutputStream

/** Minimal valid audio-only `.m4a` ISO BMFF fixture that already has zero timestamps and no metadata boxes (#5133). */
internal fun minimalCleanM4aBytes(audioPayload: ByteArray = "captured audio".toByteArray(Charsets.UTF_8)): ByteArray =
    buildSyntheticVoiceM4a(
        audioPayload = audioPayload,
        creationTime = 0,
        modificationTime = 0,
        androidVersionTag = null,
    )

/** Audio-only `.m4a` fixture with non-zero header timestamps and a `moov/meta` Android version box (#5133). */
internal fun taggedVoiceM4aBytes(
    audioPayload: ByteArray = "voice-aac-samples".toByteArray(Charsets.UTF_8),
    androidVersionTag: String = "com.android.version\u0000Android 15",
): ByteArray =
    buildSyntheticVoiceM4a(
        audioPayload = audioPayload,
        creationTime = 0x65432101,
        modificationTime = 0x65432102,
        androidVersionTag = androidVersionTag,
    )

private fun buildSyntheticVoiceM4a(
    audioPayload: ByteArray,
    creationTime: Int,
    modificationTime: Int,
    androidVersionTag: String?,
): ByteArray {
    val ftyp =
        isoBox(
            "ftyp",
            ascii("M4A "),
            u32be(0),
            ascii("M4A "),
            ascii("mp42"),
        )
    val mdat = isoBox("mdat", audioPayload)
    val mvhd =
        isoFullBox(
            "mvhd",
            version = 0,
            flags = 0,
            u32be(creationTime),
            u32be(modificationTime),
            u32be(48_000),
            u32be(48_000),
            ByteArray(80),
        )
    val tkhd =
        isoFullBox(
            "tkhd",
            version = 0,
            flags = 3,
            u32be(creationTime),
            u32be(modificationTime),
            u32be(1),
            ByteArray(68),
        )
    val mdhd =
        isoFullBox(
            "mdhd",
            version = 0,
            flags = 0,
            u32be(creationTime),
            u32be(modificationTime),
            u32be(48_000),
            u32be(48_000),
            ByteArray(4),
        )
    val hdlr =
        isoFullBox(
            "hdlr",
            version = 0,
            flags = 0,
            u32be(0),
            ascii("soun"),
            ByteArray(12),
            byteArrayOf(0),
        )
    val mdia = isoBox("mdia", mdhd, hdlr)
    val trak = isoBox("trak", tkhd, mdia)
    val moovChildren =
        buildList {
            add(mvhd)
            add(trak)
            androidVersionTag?.let { tag -> add(isoFullBox("meta", version = 0, flags = 0, ascii(tag))) }
        }
    val moov = isoBox("moov", *moovChildren.toTypedArray())
    return concat(ftyp, mdat, moov)
}

private fun isoFullBox(
    type: String,
    version: Int,
    flags: Int,
    vararg body: ByteArray,
): ByteArray {
    val header =
        byteArrayOf(
            (version and 0xff).toByte(),
            ((flags ushr 16) and 0xff).toByte(),
            ((flags ushr 8) and 0xff).toByte(),
            (flags and 0xff).toByte(),
        )
    return isoBox(type, header, *body)
}

private fun isoBox(
    type: String,
    vararg body: ByteArray,
): ByteArray {
    val payload = concat(*body)
    return concat(u32be(8 + payload.size), ascii(type), payload)
}

private fun ascii(text: String): ByteArray = text.toByteArray(Charsets.ISO_8859_1)

private fun u32be(value: Int): ByteArray =
    byteArrayOf(
        ((value ushr 24) and 0xff).toByte(),
        ((value ushr 16) and 0xff).toByte(),
        ((value ushr 8) and 0xff).toByte(),
        (value and 0xff).toByte(),
    )

private fun concat(vararg parts: ByteArray): ByteArray =
    ByteArrayOutputStream().apply { parts.forEach(::write) }.toByteArray()
