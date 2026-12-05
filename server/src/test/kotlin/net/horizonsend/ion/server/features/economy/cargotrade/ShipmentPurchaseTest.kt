package net.horizonsend.ion.server.features.economy.cargotrade

import net.horizonsend.ion.server.features.starship.remainingJumpFreighterCapacity
import net.horizonsend.ion.server.features.starship.starshipCargoCapacity
import net.horizonsend.ion.server.gui.invui.misc.util.input.validator.ValidatorResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ShipmentPurchaseTest {
	@ParameterizedTest
	@ValueSource(ints = [1, 10, 219, 220, 500, 1000, 1200, 1251, 1252])
	fun `automated Jump Freighter accepts quantities up to the slot count`(count: Int) {
		val capacity = remainingJumpFreighterCapacity(count, loadedCrates = 0)
		val range = shipmentQuantityRange(1, 219, capacity, useFullCapacity = true)
		assertEquals(count, range.last)
		assertEquals(ValidatorResult.ValidatorSuccessSingleEntry(count), ShipmentQuantityValidator(range).isValid(count.toString()))
	}

	@Test
	fun `freighter manual and automated limits agree with ship detection`() {
		assertEquals(1252, starshipCargoCapacity(24000, 7.0, isJumpFreighter = true))
		assertEquals(1252, starshipCargoCapacity(32000, 7.0, isJumpFreighter = true))
		assertEquals(104, starshipCargoCapacity(22000, 0.706, isJumpFreighter = false))
		val manual = ShipmentQuantityValidator(shipmentQuantityRange(1, 219, remainingJumpFreighterCapacity(1500, 0), true))
		assertEquals(ValidatorResult.ValidatorSuccessSingleEntry(1252), manual.isValid("1252"))
		assertInstanceOf(ValidatorResult.FailureResult::class.java, manual.isValid("1253"))
	}

	@Test
	fun `both occupied capacity and available slots constrain a partially loaded freighter`() {
		assertEquals(252, remainingJumpFreighterCapacity(400, loadedCrates = 1000))
		assertEquals(200, remainingJumpFreighterCapacity(200, loadedCrates = 1000))
		assertEquals(0, remainingJumpFreighterCapacity(200, loadedCrates = 1252))
		val validator = ShipmentQuantityValidator(1..remainingJumpFreighterCapacity(400, loadedCrates = 1000))
		assertEquals(ValidatorResult.ValidatorSuccessSingleEntry(252), validator.isValid("252"))
		assertInstanceOf(ValidatorResult.FailureResult::class.java, validator.isValid("253"))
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
