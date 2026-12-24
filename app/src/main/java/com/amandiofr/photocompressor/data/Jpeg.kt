package com.amandiofr.photocompressor.data

/**
 * Lecture et assemblage de fichiers JPEG au niveau des segments, sans dépendance Android.
 * Les blocs de métadonnées sont recopiés octet par octet : rien n'est réinterprété, donc
 * rien ne peut être abîmé (MakerNote, commentaires, GPS…).
 */
object Jpeg {
    private const val APP1  = 0xE1 // Exif, XMP
    private const val APP2  = 0xE2 // MPF (images secondaires), ICC
    private const val APP13 = 0xED // IPTC
    private const val SOS   = 0xDA
    private const val EOI   = 0xD9

    private val EXIF         = "Exif\u0000\u0000".latin1()
    private val XMP          = "http://ns.adobe.com/xap/1.0/\u0000".latin1()
    private val XMP_EXTENDED = "http://ns.adobe.com/xmp/extension/\u0000".latin1()
    private val MPF          = "MPF\u0000".latin1()

    /** Segment complet : [start] pointe sur l'octet 0xFF, [end] est exclu. */
    private class Segment(val marker: Int, val start: Int, val end: Int) {
        val payload get() = start + 4
    }

    private class Header(val segments: List<Segment>, val scanStart: Int)

    /** Vrai si le fichier va jusqu'au marqueur de fin d'image (ni tronqué, ni vide). */
    fun isComplete(jpeg: ByteArray): Boolean {
        val scanStart = parse(jpeg)?.scanStart ?: return false
        for (i in scanStart until jpeg.size - 1) {
            if (jpeg.u8(i) == 0xFF && jpeg.u8(i + 1) == EOI) return true
        }
        return false
    }

    /** Photo animée (Samsung ou Google) : une vidéo est rangée après l'image et serait perdue. */
    fun isMotionPhoto(jpeg: ByteArray): Boolean {
        val xmp = parse(jpeg)?.segments.orEmpty()
            .filter { it.marker == APP1 && jpeg.hasAt(it.payload, XMP) }
            .joinToString("") { String(jpeg, it.start, it.end - it.start, Charsets.ISO_8859_1) }
        return Regex("""(MotionPhoto|MicroVideo)(\s*=\s*["']|>)1""").containsMatchIn(xmp) ||
            jpeg.contains("MotionPhoto_Data".latin1())
    }

    /** [compressed] avec les blocs de métadonnées de [original]. */
    fun withMetadataOf(original: ByteArray, compressed: ByteArray): ByteArray {
        val source = requireNotNull(parse(original)) { "Not a JPEG" }.segments
        val target = requireNotNull(parse(compressed)) { "Not a JPEG" }.segments

        // Le XMP d'une photo HDR décrit des images annexes par leur taille : après compression il
        // serait faux, et Android en écrit un nouveau. Les autres XMP sont gardés.
        val sourceXmp = source.filter { it.isXmp(original) }
        val keepXmp = target.none { it.isXmp(compressed) } && sourceXmp.none {
            val text = String(original, it.start, it.end - it.start, Charsets.ISO_8859_1)
            "hdr-gain-map" in text || "Container:Directory" in text
        }

        val kept = source.filter {
            it.marker == APP13 ||
                (it.marker == APP1 && original.hasAt(it.payload, EXIF)) ||
                (keepXmp && it.isXmp(original))
        }
        val result = ByteArray(compressed.size + kept.sumOf { it.end - it.start })
        compressed.copyInto(result, 0, 0, 2)
        var pos = 2
        kept.forEach {
            original.copyInto(result, pos, it.start, it.end)
            pos += it.end - it.start
        }
        compressed.copyInto(result, pos, 2)
        return result
    }

    /**
     * Le bloc MPF des photos HDR contient la taille de l'image principale, qui change quand on
     * insère des métadonnées. Corrige [jpeg] sur place ; sans effet s'il n'y a pas de bloc MPF.
     */
    fun fixPrimaryImageSize(jpeg: ByteArray) {
        val segment = parse(jpeg)?.segments?.firstOrNull { it.marker == APP2 && jpeg.hasAt(it.payload, MPF) } ?: return
        val base = segment.payload + MPF.size
        if (base + 8 > segment.end) return
        val little = jpeg.u8(base) == 'I'.code

        fun shift(i: Int, bytes: Int) = 8 * (if (little) i else bytes - 1 - i)
        fun read(at: Int, bytes: Int): Int {
            if (at < base || at + bytes > segment.end) return -1
            return (0 until bytes).fold(0) { acc, i -> acc or (jpeg.u8(at + i) shl shift(i, bytes)) }
        }

        val ifd = base + read(base + 4, 4)
        for (n in 0 until read(ifd, 2)) {
            val entry = ifd + 2 + n * 12
            if (read(entry, 2) != 0xB002) continue // liste des images, 16 octets chacune
            val images = base + read(entry + 8, 4)
            if (images < base || images + 32 > segment.end) return
            val secondOffset = read(images + 16 + 8, 4)
            if (secondOffset <= 0 || base + secondOffset >= jpeg.size) return
            val primarySize = base + secondOffset
            for (i in 0 until 4) jpeg[images + 4 + i] = (primarySize ushr shift(i, 4)).toByte()
            return
        }
    }

    private fun Segment.isXmp(jpeg: ByteArray) =
        marker == APP1 && (jpeg.hasAt(payload, XMP) || jpeg.hasAt(payload, XMP_EXTENDED))

    /** Segments situés avant les données d'image, ou null si ce n'est pas un JPEG lisible. */
    private fun parse(jpeg: ByteArray): Header? {
        if (jpeg.size < 4 || jpeg.u8(0) != 0xFF || jpeg.u8(1) != 0xD8) return null
        val segments = mutableListOf<Segment>()
        var pos = 2
        while (pos + 4 <= jpeg.size) {
            if (jpeg.u8(pos) != 0xFF) return null
            val marker = jpeg.u8(pos + 1)
            if (marker == 0xFF) { pos++; continue } // octet de remplissage
            val length = (jpeg.u8(pos + 2) shl 8) or jpeg.u8(pos + 3)
            val end = pos + 2 + length
            if (length < 2 || end > jpeg.size) return null
            if (marker == SOS) return Header(segments, end)
            segments += Segment(marker, pos, end)
            pos = end
        }
        return null
    }

    private fun String.latin1() = toByteArray(Charsets.ISO_8859_1)
    private fun ByteArray.u8(i: Int) = this[i].toInt() and 0xFF
    private fun ByteArray.hasAt(at: Int, other: ByteArray): Boolean =
        at + other.size <= size && other.indices.all { this[at + it] == other[it] }
    private fun ByteArray.contains(other: ByteArray): Boolean {
        for (i in 0..size - other.size) if (this[i] == other[0] && hasAt(i, other)) return true
        return false
    }
}
