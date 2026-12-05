package net.horizonsend.ion.server.features.economy.cargotrade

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
	@ValueSource(ints = [1, 10, 219, 220, 1200])
	fun `automated Jump Freighter accepts quantities up to the slot count`(count: Int) {
		val range = shipmentQuantityRange(1, 219, capacity = count, useFullCapacity = true)
		assertEquals(count, range.last)
		assertEquals(ValidatorResult.ValidatorSuccessSingleEntry(count), ShipmentQuantityValidator(range).isValid(count.toString()))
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
