package dev.shibasis.reaktor.blueprint

/**
 * World measurements of a card on a map with reading tiers. A host places its cards, ports and rows by them, so that
 * what is drawn, where wires end and what a press means all agree.
 */
object BlueprintPlate {
    const val Width = 352.0
    const val Height = 232.0

    /** Middle of the line that says what a card needs and opens. The ports of those wires sit beside it. */
    const val PortLine = 91.0

    /** Distance between ports on one edge. */
    const val PortPitch = 26.0

    const val RowsTop = 114.0
    const val RowPitch = 22.0

    /** How many lines of rows a closed card has room for. */
    const val PreviewLines = 5

    private const val Foot = 8.0

    /** Middle of a row, counted from the top of its card. */
    fun rowMiddle(row: Int): Double = RowsTop + (row + 0.5) * RowPitch

    /** Height of a card that shows [rows] rows. A card with few of them keeps the height it has while closed. */
    fun height(rows: Int): Double = maxOf(Height, RowsTop + rows * RowPitch + Foot)
}
