package net.horizonsend.ion.server.features.starship

import kotlin.math.sqrt

internal const val JUMP_FREIGHTER_CARGO_CAPACITY = 1_252

internal fun starshipCargoCapacity(size: Int, multiplier: Double, isJumpFreighter: Boolean): Int =
	if (isJumpFreighter) JUMP_FREIGHTER_CARGO_CAPACITY
	else (minOf(0.015 * size, sqrt(size.toDouble())) * multiplier).toInt()

internal fun remainingJumpFreighterCapacity(availableSlots: Int, loadedCrates: Int): Int =
	minOf(availableSlots, (JUMP_FREIGHTER_CARGO_CAPACITY - loadedCrates).coerceAtLeast(0))
