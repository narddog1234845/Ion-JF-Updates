package net.horizonsend.ion.server.features.economy.city

import net.horizonsend.ion.common.database.objId
import net.horizonsend.ion.common.database.schema.nations.NPCTerritoryOwner
import net.horizonsend.ion.common.database.schema.nations.Territory
import net.horizonsend.ion.server.miscellaneous.utils.InteractionDebounce
import org.bukkit.Location
import org.bukkit.World
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.Polygon
import java.lang.reflect.Proxy
import java.util.UUID

class TradeNpcLookupTest {
	private val alphaWorld = testWorld("tradealpha")
	private val bravoWorld = testWorld("tradebravo")
	private val alpha = TradeCityData(objId<NPCTerritoryOwner>(), TradeCityType.TRADE_WORLD, objId<Territory>(), "Alpha")
	private val bravo = TradeCityData(objId<NPCTerritoryOwner>(), TradeCityType.TRADE_WORLD, objId<Territory>(), "Bravo")
	private val pilot = Location(alphaWorld, 0.0, 80.0, 0.0)

	@Test
	fun `nearby Alpha importer uses its registered city outside the backing polygon`() {
		val backingPolygon = Polygon(intArrayOf(-5, 5, 5, -5), intArrayOf(-5, -5, 5, 5), 4)
		val importer = Location(alphaWorld, 30.0, 80.0, 0.0)
		assertFalse(backingPolygon.contains(importer.blockX, importer.blockZ))
		assertEquals(TradeNpcLookup.Found(alpha), resolveTradeNpc(pilot, importer, "tradealpha", alpha))
	}

	@Test
	fun `live NPC range is inclusive at 200 blocks and requires the registered world`() {
		assertEquals(TradeNpcLookup.Found(alpha), resolveTradeNpc(pilot, Location(alphaWorld, 200.0, 80.0, 0.0), "tradealpha", alpha))
		assertEquals(TradeNpcLookup.Unavailable(TradeNpcProblem.OUT_OF_RANGE),
			resolveTradeNpc(pilot, Location(alphaWorld, 200.0, 81.0, 0.0), "tradealpha", alpha))
		assertEquals(TradeNpcLookup.Unavailable(TradeNpcProblem.WRONG_WORLD),
			resolveTradeNpc(pilot, Location(bravoWorld, 30.0, 80.0, 0.0), "tradebravo", bravo))
		assertEquals(TradeNpcLookup.Unavailable(TradeNpcProblem.WRONG_WORLD),
			resolveTradeNpc(pilot, Location(alphaWorld, 30.0, 80.0, 0.0), "tradebravo", bravo))
	}

	@Test
	fun `lookup reports registration spawn and trade city failures separately`() {
		val nearby = Location(alphaWorld, 30.0, 80.0, 0.0)
		assertEquals(TradeNpcLookup.Unavailable(TradeNpcProblem.NO_REGISTRATION), selectTradeNpc(emptySequence()))
		assertEquals(TradeNpcLookup.Unavailable(TradeNpcProblem.NOT_SPAWNED), resolveTradeNpc(pilot, null, "tradealpha", alpha))
		assertEquals(TradeNpcLookup.Unavailable(TradeNpcProblem.MISSING_TERRITORY), resolveTradeNpc(pilot, nearby, null, null))
		assertEquals(TradeNpcLookup.Unavailable(TradeNpcProblem.UNREGISTERED_CITY), resolveTradeNpc(pilot, nearby, "tradealpha", null))
	}

	@Test
	fun `two NPCs for the same destination are unambiguous while different cities are reported`() {
		assertEquals(TradeNpcLookup.Found(alpha), selectTradeNpc(sequenceOf(TradeNpcLookup.Found(alpha), TradeNpcLookup.Found(alpha))))
		assertEquals(
			TradeNpcLookup.Unavailable(TradeNpcProblem.MULTIPLE_DESTINATIONS, listOf("Alpha", "Bravo")),
			selectTradeNpc(sequenceOf(TradeNpcLookup.Found(bravo), TradeNpcLookup.Found(alpha)))
		)
	}

	@Test
	fun `repeated NPC clicks are dispatched once per player and NPC`() {
		val clicks = InteractionDebounce<UUID>(quietTicks = 3)
		val player = UUID.randomUUID()
		val importer = UUID.randomUUID()
		assertTrue(clicks.accept(100, player, importer))
		assertFalse(clicks.accept(100, player, importer))
		assertFalse(clicks.accept(101, player, importer))
		assertTrue(clicks.accept(101, UUID.randomUUID(), importer))
		assertTrue(clicks.accept(101, player, UUID.randomUUID()))
		assertTrue(clicks.accept(104, player, importer))
	}

	private fun testWorld(name: String): World {
		return Proxy.newProxyInstance(World::class.java.classLoader, arrayOf(World::class.java)) { proxy, method, args ->
			when (method.name) {
				"getName", "toString" -> name
				"equals" -> proxy === args[0]
				"hashCode" -> System.identityHashCode(proxy)
				else -> error("Unexpected World call ${method.name}")
			}
		} as World
	}
}
