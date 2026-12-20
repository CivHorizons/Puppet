package net.civhorizons.puppet.scenario

/**
 * A block position relative to a scenario's own origin, which sits one block above the flat ground's surface, so
 * y = 1 stands on the ground. Name the spots a suite uses, such as `val BLOCK = pos(0, 1, 0)`, rather than repeating
 * numbers.
 */
data class Pos(val x: Int, val y: Int, val z: Int) {

    operator fun plus(other: Pos) = Pos(x + other.x, y + other.y, z + other.z)

    /**
     * This position moved by [dx], [dy] and [dz].
     */
    fun offset(dx: Int = 0, dy: Int = 0, dz: Int = 0) = Pos(x + dx, y + dy, z + dz)

    override fun toString() = "$x, $y, $z"
}

/**
 * The position [x], [y], [z] relative to the scenario's origin.
 */
fun pos(x: Int, y: Int, z: Int) = Pos(x, y, z)
