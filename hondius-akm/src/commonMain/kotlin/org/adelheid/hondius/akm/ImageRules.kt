package org.adelheid.hondius.akm

import org.adelheid.hondius.container.FormatError
import org.adelheid.hondius.container.FormatException

/**
 * What an inline image may contain: pixels and what is needed to decode them, and nothing about who made it, when,
 * where or with what. The checks walk the image file's own structure; no pixel is decoded.
 */
internal object ImageRules {
	private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
	private val PNG_CHUNKS = setOf("IHDR", "PLTE", "IDAT", "IEND", "tRNS", "sRGB")
	private val WEBP_CHUNKS = setOf("VP8 ", "VP8L", "VP8X", "ALPH")

	/** The content type by which ISO/IEC 23008-12 has an XMP packet held, as an item of the type `mime`. */
	private const val XMP_CONTENT_TYPE = "application/rdf+xml"

	fun check(format: ImageFormat, data: ByteArray, what: String) {
		if (data.isEmpty()) throw FormatException(FormatError.BAD_IMAGE, "$what has an empty image")
		when (format) {
			ImageFormat.PNG -> checkPng(data, what)
			ImageFormat.WEBP -> checkWebp(data, what)
			ImageFormat.AVIF -> checkAvif(data, what)
		}
	}

	private fun checkPng(data: ByteArray, what: String) {
		if (data.size < PNG_SIGNATURE.size || PNG_SIGNATURE.indices.any { data[it] != PNG_SIGNATURE[it] }) fail("$what is not a PNG file")
		var position = PNG_SIGNATURE.size
		var first = true
		var ended = false
		while (position < data.size) {
			if (ended) fail("$what has data after the end of its PNG")
			if (data.size - position < 12) fail("$what has a PNG cut short")
			val length = big(data, position)
			val type = ascii(data, position + 4)
			if (length < 0 || length > data.size - position - 12) fail("$what has a PNG cut short")
			if (first && type != "IHDR") fail("$what has a PNG that does not start with its header")
			if (type !in PNG_CHUNKS) fail("$what has a PNG with a '$type' chunk, which an image may not carry")
			ended = type == "IEND"
			first = false
			position += 12 + length
		}
		if (!ended) fail("$what has a PNG without its end")
	}

	private fun checkWebp(data: ByteArray, what: String) {
		if (data.size < 12 || ascii(data, 0) != "RIFF" || ascii(data, 8) != "WEBP") fail("$what is not a WebP file")
		if (little(data, 4).toLong() + 8 != data.size.toLong()) fail("$what has a WebP whose declared size is not its size")
		var position = 12
		while (position < data.size) {
			if (data.size - position < 8) fail("$what has a WebP cut short")
			val type = ascii(data, position)
			val length = little(data, position + 4)
			if (length < 0 || length > data.size - position - 8) fail("$what has a WebP cut short")
			if (type !in WEBP_CHUNKS) fail("$what has a WebP with a '$type' chunk, which an image may not carry")
			// Chunks are padded to an even length
			position += 8 + length + (length and 1)
		}
	}

	private fun checkAvif(data: ByteArray, what: String) {
		if (data.size < 16 || ascii(data, 4) != "ftyp") fail("$what is not an AVIF file")
		val boxSize = big(data, 0)
		if (boxSize < 16 || boxSize > data.size) fail("$what is not an AVIF file")
		val brands = (8 until boxSize - 3 step 4).filter { it != 12 }.map { ascii(data, it) }
		if ("avis" in brands) fail("$what is an AVIF image sequence, which an image may not be")
		if ("avif" !in brands) fail("$what is not an AVIF file")

		var hasItems = false
		var position = 0
		while (position < data.size) {
			val box = box(data, position, data.size, atTopLevel = true, what)
			when (box.type) {
				"moov", "moof" -> fail("$what is an AVIF image sequence, which an image may not be")
				"meta" -> {
					checkAvifItems(data, box, what)
					hasItems = true
				}
			}
			position = box.end
		}
		if (!hasItems) fail("$what has an AVIF without its items")
	}

	/** Reads the item entries of a `meta` box: the `infe` boxes of its `iinf` box, however many the box says it holds. */
	private fun checkAvifItems(data: ByteArray, meta: Box, what: String) {
		var listsItems = false
		var position = fullBoxContent(meta, what)
		while (position < meta.end) {
			val child = box(data, position, meta.end, atTopLevel = false, what)
			if (child.type == "iinf") {
				listsItems = true
				val version = data[fullBoxContent(child, what) - 4].toInt() and 0xFF
				// The entry count: 16 bits in version 0, 32 after
				var entry = fullBoxContent(child, what) + if (version == 0) 2 else 4
				if (entry > child.end) fail("$what has an AVIF cut short")
				while (entry < child.end) {
					val item = box(data, entry, child.end, atTopLevel = false, what)
					if (item.type == "infe") checkAvifItem(data, item, what)
					entry = item.end
				}
			}
			position = child.end
		}
		if (!listsItems) fail("$what has an AVIF without its items")
	}

	/**
	 * One item entry. Versions 0 and 1 hold an id, a protection index, a name and a content type; versions 2 and 3 an id of
	 * 16 or 32 bits, a protection index, the item's type and a name, then a content type when the type is `mime`.
	 */
	private fun checkAvifItem(data: ByteArray, entry: Box, what: String) {
		val content = fullBoxContent(entry, what)
		val contentType: String? = when (val version = data[content - 4].toInt() and 0xFF) {
			0, 1 -> text(data, afterText(data, content + 4, entry.end, what), entry.end, what)
			2, 3 -> {
				val typeAt = content + (if (version == 2) 2 else 4) + 2
				if (entry.end - typeAt < 4) fail("$what has an AVIF cut short")
				val nameAt = typeAt + 4
				when (ascii(data, typeAt)) {
					"Exif" -> fail("$what has an AVIF with an Exif item, which an image may not carry")
					"mime" -> text(data, afterText(data, nameAt, entry.end, what), entry.end, what)
					else -> null
				}
			}
			else -> fail("$what has an AVIF with an item entry of version $version, which is not known")
		}
		if (contentType?.lowercase() == XMP_CONTENT_TYPE) fail("$what has an AVIF with an XMP item, which an image may not carry")
	}

	/** One box of an ISO base media file: where its content starts, and where the box ends. */
	private class Box(val type: String, val content: Int, val end: Int)

	/**
	 * Reads the header of the box at [at], which lies within [limit]. A size of 1 is followed by the size in 64 bits; a
	 * size of 0 runs to the end of the file, which only a box of the file itself may say.
	 */
	private fun box(data: ByteArray, at: Int, limit: Int, atTopLevel: Boolean, what: String): Box {
		if (limit - at < 8) fail("$what has an AVIF cut short")
		val declared = big(data, at).toLong() and 0xFFFFFFFFL
		var header = 8
		val size: Long = when (declared) {
			0L -> if (atTopLevel) (limit - at).toLong() else fail("$what has an AVIF with a box of no size inside another")
			1L -> {
				header = 16
				if (limit - at < header || big(data, at + 8) != 0) fail("$what has an AVIF cut short")
				big(data, at + 12).toLong() and 0xFFFFFFFFL
			}
			else -> declared
		}
		if (size < header || size > limit - at) fail("$what has an AVIF cut short")
		return Box(ascii(data, at + 4), at + header, at + size.toInt())
	}

	/** Where the content of a box that opens with a version and flags starts. */
	private fun fullBoxContent(box: Box, what: String): Int {
		if (box.end - box.content < 4) fail("$what has an AVIF cut short")
		return box.content + 4
	}

	/** The position after the text that starts at [at] and ends with a zero byte before [end]. */
	private fun afterText(data: ByteArray, at: Int, end: Int, what: String): Int {
		var position = at
		while (position < end && data[position] != 0.toByte()) position++
		if (position >= end) fail("$what has an AVIF cut short")
		return position + 1
	}

	private fun text(data: ByteArray, at: Int, end: Int, what: String): String {
		val after = afterText(data, at, end, what)
		val out = StringBuilder(after - 1 - at)
		for (i in at until after - 1) out.append((data[i].toInt() and 0xFF).toChar())
		return out.toString()
	}

	private fun fail(message: String): Nothing = throw FormatException(FormatError.BAD_IMAGE, message)

	private fun big(data: ByteArray, at: Int): Int =
		((data[at].toInt() and 0xFF) shl 24) or ((data[at + 1].toInt() and 0xFF) shl 16) or
			((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF)

	private fun little(data: ByteArray, at: Int): Int =
		(data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8) or
			((data[at + 2].toInt() and 0xFF) shl 16) or ((data[at + 3].toInt() and 0xFF) shl 24)

	private fun ascii(data: ByteArray, at: Int): String {
		val out = StringBuilder(4)
		for (i in 0 until 4) out.append((data[at + i].toInt() and 0xFF).toChar())
		return out.toString()
	}
}
