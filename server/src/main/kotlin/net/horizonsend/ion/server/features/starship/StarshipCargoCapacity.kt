package net.horizonsend.ion.server.features.starship

import kotlin.math.sqrt

internal const val EVENT_SHIP_PERMISSION = "ion.ships.eventship"

internal fun isFreightTestingShip(type: String): Boolean =
	type == "UNIDENTIFIEDSHIP" || type == "TESTINGSHIP"

internal fun hasFreightCapacity(type: String, canTestEventShips: Boolean): Boolean =
	type == "JUMP_FREIGHTER" || (canTestEventShips && isFreightTestingShip(type))

internal fun starshipCargoCapacity(size: Int, multiplier: Double): Int =
	(minOf(0.015 * size, sqrt(size.toDouble())) * multiplier).toInt()
