package app.repouploader

import java.math.BigInteger

/** Matches numbered versions of one file: the same name with different numbers in it. The extension is left alone. */
object Versions {
    private val digits = Regex("\\d+")

    /** The name with its numbers blanked, and the numbers. Null when there are none. */
    fun of(name: String): Pair<String, List<BigInteger>>? {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val stem = name.substring(0, dot)
        val numbers = digits.findAll(stem).map { BigInteger(it.value) }.toList()
        return if (numbers.isEmpty()) null else digits.replace(stem, "#") + name.substring(dot) to numbers
    }

    /** The highest of [others] that is a lower version of [name], or null. */
    fun previous(name: String, others: List<String>): String? {
        val (shape, mine) = of(name) ?: return null
        fun compare(a: List<BigInteger>, b: List<BigInteger>) =
            a.indices.firstNotNullOfOrNull { i -> a[i].compareTo(b[i]).takeIf { it != 0 } } ?: 0
        return others.mapNotNull { other -> of(other)?.takeIf { it.first == shape && compare(it.second, mine) < 0 }?.let { other to it.second } }
            .maxWithOrNull { a, b -> compare(a.second, b.second) }?.first
    }
}
