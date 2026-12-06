package net.horizonsend.ion.server.features.economy.cargotrade

import net.horizonsend.ion.server.features.economy.cargotrade.JumpFreighterCargoAutomation.CargoSlot
import net.horizonsend.ion.server.features.multiblock.type.starship.CargoPlacerInteractions
import net.horizonsend.ion.server.features.starship.hasFreightCapacity
import net.horizonsend.ion.server.features.starship.starshipCargoCapacity
import net.horizonsend.ion.server.gui.invui.misc.util.input.validator.ValidatorResult
import net.horizonsend.ion.server.miscellaneous.utils.coordinates.Vec3i
import org.bukkit.Location
import org.bukkit.block.BlockFace
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ShipmentPurchaseTest {
	@ParameterizedTest
	@ValueSource(ints = [1, 10, 219, 220, 500, 1000, 1200, 1251, 1252, 1253, 2000])
	fun `automated Jump Freighter accepts quantities up to the slot count`(count: Int) {
		val range = shipmentQuantityRange(1, 219, count, useFullCapacity = true)
		assertEquals(count, range.last)
		assertEquals(ValidatorResult.ValidatorSuccessSingleEntry(count), ShipmentQuantityValidator(range).isValid(count.toString()))
	}

	@Test
	fun `manual player purchases retain their limits`() {
		assertEquals(104, starshipCargoCapacity(22000, 0.706))
		val manual = ShipmentQuantityValidator(shipmentQuantityRange(1, 219, MANUAL_FREIGHT_PURCHASE_LIMIT, true))
		assertEquals(ValidatorResult.ValidatorSuccessSingleEntry(1252), manual.isValid("1252"))
		assertInstanceOf(ValidatorResult.FailureResult::class.java, manual.isValid("1253"))
	}

	@ParameterizedTest
	@ValueSource(strings = ["UNIDENTIFIEDSHIP", "TESTINGSHIP"])
	fun `freight testing ship capacity requires event ship permission`(type: String) {
		assertFalse(hasFreightCapacity(type, canTestEventShips = false))
		assertTrue(hasFreightCapacity(type, canTestEventShips = true))
		assertEquals(1..1300, shipmentQuantityRange(1, 219, 1300, useFullCapacity = true))
	}

	@Test
	fun `freight ship access preserves normal Jump Freighters and rejects other ships`() {
		assertTrue(hasFreightCapacity("JUMP_FREIGHTER", canTestEventShips = false))
		assertFalse(hasFreightCapacity("BARGE", canTestEventShips = true))
	}

	@Test
	fun `shipment listener signatures can be resolved without Vault`() {
		// Bukkit inspects every declared method, including compiler-generated callbacks.
		val methods = ShipmentManager::class.java.declaredMethods
		assertTrue(methods.any { it.name == "onCrateClick" })
		assertFalse(methods.any { method ->
			(listOf(method.returnType) + method.parameterTypes).any { it.name.startsWith("net.milkbowl.vault.") }
		})
	}

	@Test
	fun `a duplicate sign callback runs once for each player and terminal in a tick`() {
		val clicks = CargoPlacerInteractions()
		val player = UUID.randomUUID()
		val sign = Location(null, 4.0, 100.0, 8.0)
		assertTrue(clicks.accept(100, player, sign))
		assertFalse(clicks.accept(100, player, sign.clone()))
		assertTrue(clicks.accept(100, UUID.randomUUID(), sign))
		assertTrue(clicks.accept(100, player, sign.clone().add(1.0, 0.0, 0.0)))
		assertTrue(clicks.accept(101, player, sign))
	}

	@Test
	fun `amount above available slots is rejected and a full hold has no valid quantities`() {
		val validator = ShipmentQuantityValidator(shipmentQuantityRange(1, 219, 252, useFullCapacity = true))
		assertEquals(ValidatorResult.ValidatorSuccessSingleEntry(252), validator.isValid("252"))
		assertInstanceOf(ValidatorResult.FailureResult::class.java, validator.isValid("253"))
		assertTrue(shipmentQuantityRange(1, 219, 0, useFullCapacity = true).isEmpty())
	}

	@Test
	fun `physical reservations accept 2000 separated slots and skip conflicting slots`() {
		val available = (0 until 2000).map { i ->
			CargoSlot(Vec3i(i * 2, 79, 0), Vec3i(i * 2, 80, 0), BlockFace.UP)
		}
		val duplicateTarget = CargoSlot(Vec3i(0, 81, 0), available.first().crate, BlockFace.DOWN)
		val adjacent = CargoSlot(Vec3i(1, 79, 0), Vec3i(1, 80, 0), BlockFace.UP)
		val candidates = listOf(available.first(), duplicateTarget, adjacent) + available.drop(1)
		assertEquals(available, reserveNonAdjacentSlots(candidates, Int.MAX_VALUE))
		assertEquals(available.take(1253), reserveNonAdjacentSlots(candidates, 1253))
		assertTrue(reserveNonAdjacentSlots(candidates, 0).isEmpty())
	}

	@Test
	fun `loading permits six crates per second without catching up after a stalled tick`() {
		val first = 1_000L
		val seventh = generateSequence(first, ::nextCargoLoadAt).elementAt(6)
		assertTrue(seventh - first > 1_000_000_000L)
		val delayedPlacement = seventh + 4_000_000_000L
		assertTrue(nextCargoLoadAt(delayedPlacement) - delayedPlacement >= 166_666_667L)
	}

	@Test
	fun `normal purchases and other ship types retain the configured maximum`() {
		val range = shipmentQuantityRange(1, 219, capacity = 1200, useFullCapacity = false)
		val validator = ShipmentQuantityValidator(range)
		assertEquals(ValidatorResult.ValidatorSuccessSingleEntry(219), validator.isValid("219"))
		assertInstanceOf(ValidatorResult.FailureResult::class.java, validator.isValid("220"))
		assertEquals(1..10, shipmentQuantityRange(1, 219, capacity = 10, useFullCapacity = false))
	}

	@ParameterizedTest
	@ValueSource(strings = ["10", " 10 ", " 10"])
	fun `quantity input accepts digits with optional surrounding spaces`(raw: String) {
		assertEquals(ValidatorResult.ValidatorSuccessSingleEntry(10), ShipmentQuantityValidator(1..10).isValid(raw))
	}

	@ParameterizedTest
	@ValueSource(strings = ["", " ", "0", "-10", "11", "1 0", "10a", "1.0", "1,200", "2147483648"])
	fun `invalid quantities and insufficient capacity are rejected`(raw: String) {
		assertInstanceOf(ValidatorResult.FailureResult::class.java, ShipmentQuantityValidator(1..10).isValid(raw))
	}

	@Test
	fun `minimum still applies when total capacity is smaller`() {
		val range = shipmentQuantityRange(10, 219, capacity = 9, useFullCapacity = true)
		assertTrue(range.isEmpty())
		assertInstanceOf(ValidatorResult.FailureResult::class.java, ShipmentQuantityValidator(range).isValid("9"))
	}

	@Test
	fun `only one concurrent buyer can reach the charge step`() {
		val offer = ShipmentReservation()
		val start = CountDownLatch(1)
		val charges = AtomicInteger()
		Executors.newFixedThreadPool(8).use { pool ->
			val buyers = (1..32).map {
				pool.submit<Boolean> {
					check(start.await(5, TimeUnit.SECONDS))
					val claim = offer.tryReserve() ?: return@submit false
					charges.incrementAndGet()
					offer.complete(claim)
				}
			}
			start.countDown()
			assertEquals(1, buyers.count { it.get(5, TimeUnit.SECONDS) })
		}
		assertEquals(1, charges.get())
		assertFalse(offer.isAvailable)
		assertNull(offer.tryReserve())
	}

	@Test
	fun `declined or refunded purchase can retry and stale claims cannot unlock it`() {
		val offer = ShipmentReservation()
		val first = checkNotNull(offer.tryReserve())
		assertNull(offer.tryReserve())
		assertTrue(offer.release(first))
		assertTrue(offer.isAvailable)
		val retry = checkNotNull(offer.tryReserve())
		assertFalse(offer.release(first))
		assertFalse(offer.complete(first))
		assertTrue(offer.complete(retry))
		assertFalse(offer.release(retry))
		assertNull(offer.tryReserve())
	}
}
