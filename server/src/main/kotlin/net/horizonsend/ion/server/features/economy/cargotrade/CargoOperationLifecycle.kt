package net.horizonsend.ion.server.features.economy.cargotrade

import net.horizonsend.ion.common.database.schema.economy.JumpFreighterCargoOperation
import net.horizonsend.ion.common.database.schema.misc.SLPlayerId
import net.horizonsend.ion.server.features.economy.cargotrade.JumpFreighterCargoAutomation.OperationStatus
import net.horizonsend.ion.server.features.economy.cargotrade.JumpFreighterCargoAutomation.OperationType
import net.horizonsend.ion.server.features.economy.cargotrade.JumpFreighterCargoAutomation.CargoSlot
import net.horizonsend.ion.server.miscellaneous.utils.coordinates.Vec3i

internal fun haltCargoOnDisconnect(type: OperationType?): Boolean = type == OperationType.UNLOADING

internal fun canStopCargo(status: OperationStatus, type: OperationType, verifiedLoad: Boolean): Boolean = when (status) {
	OperationStatus.LOADING, OperationStatus.UNLOADING -> true
	OperationStatus.INTERRUPTED, OperationStatus.REVIEW_REQUIRED -> type == OperationType.LOADING && verifiedLoad
	else -> false
}

internal fun interruptPaidLoad(state: JumpFreighterCargoOperation, nowMillis: Long): Boolean {
	if (state.operationType != OperationType.LOADING.name || state.status != OperationStatus.LOADING.name) return false
	state.status = OperationStatus.INTERRUPTED.name
	state.updatedAtMillis = nowMillis
	return true
}

internal fun isReviewedLoad(state: JumpFreighterCargoOperation, operationId: String): Boolean =
	state.operationId == operationId && state.operationType == OperationType.LOADING.name &&
		(state.status == OperationStatus.INTERRUPTED.name || state.status == OperationStatus.REVIEW_REQUIRED.name) &&
		!state.pendingForfeiture && state.unsettledDeliveries.isEmpty()

internal fun matchesOrphanedLoadSite(
	state: JumpFreighterCargoOperation,
	captain: SLPlayerId,
	worldId: String,
	computerKey: Long
): Boolean {
	val recoverableStatus = when (state.status) {
		OperationStatus.LOADING.name, OperationStatus.INTERRUPTED.name, OperationStatus.REVIEW_REQUIRED.name -> true
		else -> false
	}
	return recoverableStatus && state.operationType == OperationType.LOADING.name &&
		state.owner == captain && state.loadWorldId == worldId && state.loadComputerKey == computerKey &&
		!state.pendingForfeiture && state.unsettledDeliveries.isEmpty()
}

internal class CargoProgressTiming(
	startNanos: Long,
	private val minNanosPerCrate: Long = 0L
) {
	private var lastProgressAt = startNanos
	private var nanosPerCrate: Double? = null

	fun recordProgress(now: Long, count: Int) {
		if (count <= 0) return
		val sample = ((now - lastProgressAt).coerceAtLeast(0L).toDouble() / count).coerceAtLeast(minNanosPerCrate.toDouble())
		nanosPerCrate = nanosPerCrate?.let { it * 0.75 + sample * 0.25 } ?: sample
		lastProgressAt = now
	}

	fun remainingMillis(remaining: Int): Long? {
		if (remaining <= 0) return null
		val estimate = nanosPerCrate ?: minNanosPerCrate.toDouble().takeIf { it > 0.0 } ?: return null
		return (estimate * remaining / 1_000_000.0).toLong()
	}
}

/** A paid checkpoint may be one crate behind a completed block write. */
internal fun reconcileLoadProgress(processed: Int, matchingSlots: List<Boolean>): Int? {
	if (processed !in 0..matchingSlots.size) return null
	val actual = matchingSlots.indexOf(false).let { if (it == -1) matchingSlots.size else it }
	if (actual < processed || actual - processed > 1 || matchingSlots.drop(actual).any { it }) return null
	return actual
}

/** A translated ship keeps the same offset between every tagged crate and its saved position. */
internal fun translateCargoSlots(slots: List<CargoSlot>, taggedCrates: Map<Int, Vec3i>): List<CargoSlot>? {
	val (firstIndex, firstPosition) = taggedCrates.entries.firstOrNull() ?: return null
	val offset = firstPosition - (slots.getOrNull(firstIndex)?.crate ?: return null)
	if (taggedCrates.any { (index, position) ->
		val crate = slots.getOrNull(index)?.crate
		crate == null || crate + offset != position
	}) return null
	return slots.map { slot -> slot.copy(piston = slot.piston + offset, crate = slot.crate + offset) }
}
