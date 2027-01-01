package com.example.procam

import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Standard Google Photos / Android Motion Photo assembler.
 *
 * Embeds a Motion Photo XMP packet (GCamera:MotionPhoto="1" + Container:Directory) right after
 * the JPEG SOI marker and appends the companion MP4 bytes directly to the end of the file.
 * Apps that don't understand Motion Photos still display the full-resolution JPEG normally.
 */
object MotionPhoto {

    /** Returns a valid Motion Photo JPEG combining [jpegBytes] and [mp4Bytes]. */
    fun assemble(jpegBytes: ByteArray, mp4Bytes: ByteArray, presentationTimestampUs: Long = 0L): ByteArray {
        if (mp4Bytes.isEmpty() || jpegBytes.size < 4 || jpegBytes[0] != 0xFF.toByte() || jpegBytes[1] != 0xD8.toByte()) {
            return jpegBytes
        }
        val xmp = buildXmpPacket(mp4Bytes.size, presentationTimestampUs).toByteArray(Charsets.UTF_8)
        val namespace = "http://ns.adobe.com/xap/1.0/".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
        val app1Payload = namespace + xmp
        val segLen = app1Payload.size + 2
        val out = ByteArrayOutputStream(jpegBytes.size + 4 + app1Payload.size + mp4Bytes.size)
        // SOI
        out.write(0xFF)
        out.write(0xD8)
        // APP1 XMP segment
        out.write(0xFF)
        out.write(0xE1)
        out.write((segLen shr 8) and 0xFF)
        out.write(segLen and 0xFF)
        out.write(app1Payload)
        // Original JPEG body (skip SOI)
        out.write(jpegBytes, 2, jpegBytes.size - 2)
        // Companion MP4 trailer
        out.write(mp4Bytes)
        return out.toByteArray()
    }

    private fun buildXmpPacket(videoSizeBytes: Int, presentationTimestampUs: Long): String = String.format(
        Locale.US,
        """<?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
   xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
   xmlns:Container="http://ns.google.com/photos/1.0/container/"
   xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
   GCamera:MotionPhoto="1"
   GCamera:MotionPhotoVersion="1"
   GCamera:MotionPhotoPresentationTimestampUs="%1${'$'}d"
   GCamera:MicroVideo="1"
   GCamera:MicroVideoVersion="1"
   GCamera:MicroVideoOffset="%2${'$'}d"
   GCamera:MicroVideoPresentationTimestampUs="%1${'$'}d">
   <Container:Directory>
    <rdf:Seq>
     <rdf:li rdf:parseType="Resource">
      <Container:Item Item:Semantic="Primary" Item:Mime="image/jpeg" Item:Length="0" Item:Padding="0"/>
     </rdf:li>
     <rdf:li rdf:parseType="Resource">
      <Container:Item Item:Semantic="MotionPhoto" Item:Mime="video/mp4" Item:Length="%2${'$'}d" Item:Padding="0"/>
     </rdf:li>
    </rdf:Seq>
   </Container:Directory>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>""",
        presentationTimestampUs, videoSizeBytes
    )
}
