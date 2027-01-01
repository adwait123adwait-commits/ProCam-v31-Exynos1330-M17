package com.example.procam

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/*
 * Ultra HDR JPEG (Google's gain-map format). The file holds:
 *   1. the normal picture, which any app can show,
 *   2. a small grey "gain map" JPEG that says how much brighter each area should look on an HDR screen,
 *   3. XMP metadata (hdrgm:* values, and a container directory) and an MPF index that points at both images.
 * Apps that don't understand gain maps show the normal picture.
 */

private const val APP2_SIZE = 90   // APP2 marker + length + "MPF\0" + 82-byte TIFF block

/** The gain map as a grey JPEG. Assumes the map's width and height are even (true for 4000x3000 photos). */
fun gainMapJpeg(hdr: HdrResult): ByteArray {
    val n = hdr.gw * hdr.gh
    val span = max(hdr.gainMax - hdr.gainMin, 0.01f)
    val y = ByteArray(n) { i ->
        ((hdr.gainMap[i] - hdr.gainMin) / span * 255f).roundToInt().coerceIn(0, 255).toByte()
    }
    val neutral = ByteArray(n / 4) { 128.toByte() }
    return yuvToJpeg(YuvFrame(hdr.gw, hdr.gh, y, neutral, neutral.copyOf()), 90)
}

/** Joins a normal JPEG and its gain map into one Ultra HDR file. */
fun assembleUltraHdr(sdr: ByteArray, gain: ByteArray, gainMin: Float, gainMax: Float): ByteArray {
    require(sdr.size > 4 && sdr[0] == 0xFF.toByte() && sdr[1] == 0xD8.toByte()) { "not a JPEG" }
    val xmp = xmpPacket(gainMin, gainMax, gain.size).toByteArray(Charsets.UTF_8)
    val app1 = segment(0xE1, "http://ns.adobe.com/xap/1.0/".toByteArray(Charsets.US_ASCII) + byteArrayOf(0) + xmp)
    val primaryBody = sdr.size - 2
    val primaryLen = 2 + app1.size + APP2_SIZE + primaryBody
    // The MP offsets count from the start of the TIFF block, which begins after SOI, APP1, and the APP2 marker, length and "MPF\0".
    val tiffStart = 2 + app1.size + 8
    val mpf = mpfSegment(primaryLen, gain.size, primaryLen - tiffStart)
    val out = ByteArrayOutputStream(primaryLen + gain.size)
    out.write(0xFF)
    out.write(0xD8)
    out.write(app1)
    out.write(mpf)
    out.write(sdr, 2, primaryBody)
    out.write(gain)
    return out.toByteArray()
}

private fun xmpPacket(gainMin: Float, gainMax: Float, gainSize: Int): String = String.format(
    Locale.US,
    """<?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
<rdf:Description rdf:about=""
 xmlns:Container="http://ns.google.com/photos/1.0/container/"
 xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
 xmlns:hdrgm="http://ns.adobe.com/hdr-gain-map/1.0/"
 hdrgm:Version="1.0" hdrgm:GainMapMin="%1${'$'}.6f" hdrgm:GainMapMax="%2${'$'}.6f" hdrgm:Gamma="1"
 hdrgm:OffsetSDR="0.015625" hdrgm:OffsetHDR="0.015625"
 hdrgm:HDRCapacityMin="%1${'$'}.6f" hdrgm:HDRCapacityMax="%2${'$'}.6f" hdrgm:BaseRenditionIsHDR="False">
<Container:Directory><rdf:Seq>
<rdf:li rdf:parseType="Resource"><Container:Item Item:Semantic="Primary" Item:Mime="image/jpeg"/></rdf:li>
<rdf:li rdf:parseType="Resource"><Container:Item Item:Semantic="GainMap" Item:Mime="image/jpeg" Item:Length="%3${'$'}d"/></rdf:li>
</rdf:Seq></Container:Directory>
</rdf:Description></rdf:RDF></x:xmpmeta>
<?xpacket end="w"?>""",
    gainMin, gainMax, gainSize
)

/** The MPF (multi-picture) APP2 segment: one entry for the normal picture and one for the gain map. */
private fun mpfSegment(primaryLen: Int, gainSize: Int, gainOffset: Int): ByteArray {
    val t = ByteBuffer.allocate(82).order(ByteOrder.LITTLE_ENDIAN)
    t.put(byteArrayOf(0x49, 0x49, 0x2A, 0x00))   // "II*\0": little-endian TIFF header
    t.putInt(8)                                   // the first IFD starts 8 bytes in
    t.putShort(3)                                 // three entries
    t.putShort(0xB000.toShort()).putShort(7).putInt(4).put("0100".toByteArray(Charsets.US_ASCII))   // MPF version
    t.putShort(0xB001.toShort()).putShort(4).putInt(1).putInt(2)                                    // number of images
    t.putShort(0xB002.toShort()).putShort(7).putInt(32).putInt(50)                                  // MP entries, at byte 50
    t.putInt(0)                                   // no next IFD
    // Entry 1: the normal picture (primary image)
    t.putInt(0x030000).putInt(primaryLen).putInt(0).putShort(0).putShort(0)
    // Entry 2: the gain map
    t.putInt(0).putInt(gainSize).putInt(gainOffset).putShort(0).putShort(0)
    val payload = byteArrayOf(0x4D, 0x50, 0x46, 0x00) + t.array()   // "MPF\0" + TIFF block
    return segment(0xE2, payload)
}

private fun segment(marker: Int, payload: ByteArray): ByteArray {
    val len = payload.size + 2
    return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + payload
}
