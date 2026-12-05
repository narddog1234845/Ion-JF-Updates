package net.horizonsend.ion.server.features.economy.cargotrade

import net.horizonsend.ion.common.database.Oid
import net.horizonsend.ion.common.database.schema.economy.CargoCrate
import net.horizonsend.ion.server.features.cache.trade.CargoCrates
import net.horizonsend.ion.server.features.economy.city.TradeCityData

/**
 * Used for shipments that haven't been claimed yet.
 */
data class UnclaimedShipment(
	val crate: Oid<CargoCrate>,
	val from: TradeCityData,
	val to: TradeCityData,
	val crateCost: Double,
	val crateRevenue: Double,
	var expiryDays: Int,
	private val fromPlanet: String,
	private val toPlanet: String
) {
	internal val reservation = ShipmentReservation()
	val isAvailable: Boolean get() = reservation.isAvailable
	val routeValue = CargoCrates[crate].getValue(fromPlanet) - CargoCrates[crate].getValue(toPlanet)
}
