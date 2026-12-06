package net.horizonsend.ion.server.features.economy.cargotrade

import net.horizonsend.ion.server.gui.invui.misc.util.input.validator.InputValidator
import net.horizonsend.ion.server.gui.invui.misc.util.input.validator.ValidatorResult
import net.kyori.adventure.text.Component.text
import java.util.concurrent.atomic.AtomicReference

internal const val MANUAL_FREIGHT_PURCHASE_LIMIT = 1_252

internal fun shipmentQuantityRange(minimum: Int, configuredMaximum: Int, capacity: Int, useFullCapacity: Boolean): IntRange {
	val maximum = if (useFullCapacity) capacity else minOf(capacity, configuredMaximum)
	return minimum..maximum
}

internal class ShipmentQuantityValidator(private val range: IntRange) : InputValidator<Int> {
	override fun isValid(input: String): ValidatorResult<Int> {
		val amount = input.trim().toIntOrNull() ?: return ValidatorResult.FailureResult(text("Amount must be an integer."))
		if (amount !in range) return ValidatorResult.FailureResult(text("Amount must be between ${range.first} and ${range.last}."))
		return ValidatorResult.ValidatorSuccessSingleEntry(amount)
	}
}

/** An offer can have one active buyer. Only that buyer's token can release or consume it. */
internal class ShipmentReservation {
	class Claim internal constructor()

	private val purchased = Claim()
	private val current = AtomicReference<Claim?>()

	val isAvailable: Boolean get() = current.get() == null

	fun tryReserve(): Claim? {
		val claim = Claim()
		return claim.takeIf { current.compareAndSet(null, it) }
	}

	fun release(claim: Claim): Boolean = current.compareAndSet(claim, null)

	fun complete(claim: Claim): Boolean = current.compareAndSet(claim, purchased)
}
