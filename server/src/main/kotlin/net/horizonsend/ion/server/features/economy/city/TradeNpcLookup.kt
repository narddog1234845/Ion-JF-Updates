package net.horizonsend.ion.server.features.economy.city

import net.horizonsend.ion.common.database.schema.economy.CityNPC
import org.bukkit.Location

internal const val TRADE_NPC_RANGE = 200

internal enum class TradeNpcProblem {
	NO_REGISTRATION, WRONG_WORLD, NOT_SPAWNED, OUT_OF_RANGE, MISSING_TERRITORY, UNREGISTERED_CITY, MULTIPLE_DESTINATIONS
}

internal sealed interface TradeNpcLookup {
	data class Found(val city: TradeCityData) : TradeNpcLookup

	data class Unavailable(val problem: TradeNpcProblem, val destinations: List<String> = emptyList()) : TradeNpcLookup {
		fun message(type: CityNPC.Type): String {
			val name = type.displayName.lowercase()
			return when (problem) {
				TradeNpcProblem.NO_REGISTRATION -> "No $name NPC is registered."
				TradeNpcProblem.WRONG_WORLD -> "No registered $name is available in this world."
				TradeNpcProblem.NOT_SPAWNED -> "The registered $name NPC is not spawned."
				TradeNpcProblem.OUT_OF_RANGE -> "The nearest spawned $name is more than $TRADE_NPC_RANGE blocks away."
				TradeNpcProblem.MISSING_TERRITORY -> "The $name NPC's registered trade territory is missing."
				TradeNpcProblem.UNREGISTERED_CITY -> "The $name NPC's territory is not registered as a trade city."
				TradeNpcProblem.MULTIPLE_DESTINATIONS -> "Multiple $name cities are within $TRADE_NPC_RANGE blocks (${destinations.joinToString()}). Move within range of just one city."
			}
		}
	}
}

internal fun resolveTradeNpc(
	playerLocation: Location,
	liveLocation: Location?,
	territoryWorld: String?,
	city: TradeCityData?
): TradeNpcLookup {
	val problem = when {
		liveLocation == null && territoryWorld == null -> TradeNpcProblem.MISSING_TERRITORY
		liveLocation == null && territoryWorld != playerLocation.world?.name -> TradeNpcProblem.WRONG_WORLD
		liveLocation == null -> TradeNpcProblem.NOT_SPAWNED
		liveLocation.world != playerLocation.world -> TradeNpcProblem.WRONG_WORLD
		liveLocation.distanceSquared(playerLocation) > TRADE_NPC_RANGE.toDouble() * TRADE_NPC_RANGE -> TradeNpcProblem.OUT_OF_RANGE
		territoryWorld == null -> TradeNpcProblem.MISSING_TERRITORY
		territoryWorld != liveLocation.world?.name -> TradeNpcProblem.WRONG_WORLD
		city == null -> TradeNpcProblem.UNREGISTERED_CITY
		else -> return TradeNpcLookup.Found(city)
	}
	return TradeNpcLookup.Unavailable(problem)
}

internal fun selectTradeNpc(candidates: Sequence<TradeNpcLookup>): TradeNpcLookup {
	var failure = TradeNpcProblem.NO_REGISTRATION
	val cities = candidates.mapNotNull {
		when (it) {
			is TradeNpcLookup.Found -> it.city
			is TradeNpcLookup.Unavailable -> {
				// Prefer diagnostics for local NPCs that passed more of the lookup checks.
				failure = maxOf(failure, it.problem)
				null
			}
		}
	}.distinctBy(TradeCityData::territoryId).toList()
	return when (cities.size) {
		0 -> TradeNpcLookup.Unavailable(failure)
		1 -> TradeNpcLookup.Found(cities.single())
		else -> TradeNpcLookup.Unavailable(TradeNpcProblem.MULTIPLE_DESTINATIONS, cities.map(TradeCityData::displayName).sorted())
	}
}
