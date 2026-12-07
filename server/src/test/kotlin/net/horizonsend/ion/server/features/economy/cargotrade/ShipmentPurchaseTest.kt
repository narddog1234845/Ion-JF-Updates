package net.horizonsend.ion.server.features.economy.cargotrade

import net.horizonsend.ion.common.database.objId
import net.horizonsend.ion.common.database.schema.economy.JumpFreighterCargoOperation
import net.horizonsend.ion.common.database.schema.starships.StarshipData
import net.horizonsend.ion.common.database.slPlayerId
import net.horizonsend.ion.server.features.economy.cargotrade.JumpFreighterCargoAutomation.CargoSlot
import net.horizonsend.ion.server.features.economy.cargotrade.JumpFreighterCargoAutomation.OperationStatus
import net.horizonsend.ion.server.features.economy.cargotrade.JumpFreighterCargoAutomation.OperationType
import net.horizonsend.ion.server.features.starship.hasFreightCapacity
import net.horizonsend.ion.server.features.starship.starshipCargoCapacity
import net.horizonsend.ion.server.gui.invui.misc.util.input.validator.ValidatorResult
import net.horizonsend.ion.server.miscellaneous.utils.InteractionDebounce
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
import org.junit.jupiter.params.provider.CsvSource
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

	@ParameterizedTest
	@CsvSource("4500, 2.0, false, 134", "12000, 1.0, false, 109", "32000, 7.0, true, 1252")
	fun `manual purchases use the unlocked trade ship capacity`(size: Int, multiplier: Double, freight: Boolean, maximum: Int) {
		val range = shipmentQuantityRange(1, 219, starshipCargoCapacity(size, multiplier), useFullCapacity = freight)
		assertEquals(1..maximum, range)
		val validator = ShipmentQuantityValidator(range)
		assertEquals(ValidatorResult.ValidatorSuccessSingleEntry(maximum), validator.isValid(maximum.toString()))
		assertInstanceOf(ValidatorResult.FailureResult::class.java, validator.isValid((maximum + 1).toString()))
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
	fun `detection and use share the same sign gesture across adjacent ticks`() {
		val clicks = InteractionDebounce<Location>(quietTicks = 5)
		val player = UUID.randomUUID()
		val sign = Location(null, 4.0, 100.0, 8.0)
		assertTrue(clicks.accept(100, player, sign))
		assertFalse(clicks.accept(100, player, sign.clone()))
		assertTrue(clicks.accept(100, UUID.randomUUID(), sign))
		assertTrue(clicks.accept(100, player, sign.clone().add(1.0, 0.0, 0.0)))
		assertFalse(clicks.accept(101, player, sign))
		assertFalse(clicks.accept(105, player, sign))
		assertTrue(clicks.accept(110, player, sign))
	}

	@Test
	fun `disconnect leaves a paid load running and halts NPC dependent import`() {
		assertFalse(haltCargoOnDisconnect(OperationType.LOADING))
		assertTrue(haltCargoOnDisconnect(OperationType.UNLOADING))
		assertFalse(haltCargoOnDisconnect(null))
	}

	@Test
	fun `reconnect accepts the same checkpoint and the single crate written before a checkpoint`() {
		assertEquals(2, reconcileLoadProgress(2, listOf(true, true, false, false)))
		assertEquals(3, reconcileLoadProgress(2, listOf(true, true, true, false)))
		assertNull(reconcileLoadProgress(2, listOf(true, false, false, false)))
		assertNull(reconcileLoadProgress(1, listOf(true, true, true, false)))
		assertNull(reconcileLoadProgress(1, listOf(true, false, true, false)))
	}

	@Test
	fun `an orphaned load requires the original captain world and ship computer`() {
		val captain = UUID.randomUUID().slPlayerId
		val load = JumpFreighterCargoOperation(
			shipId = objId<StarshipData>(), owner = captain, operationType = OperationType.LOADING.name,
			status = OperationStatus.LOADING.name, processed = 16, total = 200, startedAtMillis = 1L, updatedAtMillis = 2L,
			loadWorldId = "trade-world-id", loadComputerKey = 42L
		)
		assertTrue(matchesOrphanedLoadSite(load, captain, "trade-world-id", 42L))
		assertFalse(matchesOrphanedLoadSite(load, UUID.randomUUID().slPlayerId, "trade-world-id", 42L))
		assertFalse(matchesOrphanedLoadSite(load, captain, "another-world", 42L))
		assertFalse(matchesOrphanedLoadSite(load, captain, "trade-world-id", 43L))
		assertFalse(matchesOrphanedLoadSite(load.copy(loadWorldId = null), captain, "trade-world-id", 42L))
		assertFalse(matchesOrphanedLoadSite(load.copy(status = OperationStatus.COMPLETED.name), captain, "trade-world-id", 42L))
		assertFalse(matchesOrphanedLoadSite(load.copy(pendingForfeiture = true), captain, "trade-world-id", 42L))
		assertFalse(matchesOrphanedLoadSite(load.copy(unsettledDeliveries = mapOf("receipt" to 1)), captain, "trade-world-id", 42L))
	}

	@Test
	fun `terminal damage interrupts the paid queue once and leaves it eligible for reviewed recovery or stop`() {
		val state = JumpFreighterCargoOperation(
			shipId = objId<StarshipData>(), owner = UUID.randomUUID().slPlayerId, operationType = OperationType.LOADING.name,
			status = OperationStatus.LOADING.name, processed = 1, total = 2, startedAtMillis = 1L, updatedAtMillis = 1L,
			slotKeys = listOf("slot one", "slot two"), queuedItems = listOf("paid item"), shipmentId = "paid shipment",
			loadWorldId = "trade-world-id", loadComputerKey = 42L
		)
		val original = state.copy()
		assertFalse(isReviewedLoad(state, state.operationId))
		assertTrue(interruptPaidLoad(state, 2L))
		assertEquals(original.copy(status = OperationStatus.INTERRUPTED.name, updatedAtMillis = 2L), state)
		assertFalse(interruptPaidLoad(state, 3L))
		assertTrue(isReviewedLoad(state, state.operationId))
		assertFalse(isReviewedLoad(state, "different operation"))
		assertFalse(isReviewedLoad(state.copy(pendingForfeiture = true), state.operationId))
		assertFalse(isReviewedLoad(state.copy(status = OperationStatus.LOADING.name), state.operationId))
		assertFalse(interruptPaidLoad(state.copy(operationType = OperationType.UNLOADING.name), 3L))
		assertTrue(canStopCargo(OperationStatus.INTERRUPTED, OperationType.LOADING, verifiedLoad = true))
		assertFalse(canStopCargo(OperationStatus.INTERRUPTED, OperationType.LOADING, verifiedLoad = false))
	}

	@Test
	fun `staff recovery translates the saved queue only when every tagged crate agrees`() {
		val slots = List(1252) { index ->
			CargoSlot(Vec3i(index * 2, 81, 8), Vec3i(index * 2, 82, 8), BlockFace.UP)
		}
		val offset = Vec3i(-19, -42, -12)
		val loaded = (0 until 239).associateWith { slots[it].crate + offset }

		val translated = checkNotNull(translateCargoSlots(slots, loaded))
		assertEquals(loaded.getValue(238), translated[238].crate)
		assertEquals(slots.last().piston + offset, translated.last().piston)
		assertEquals(BlockFace.UP, translated.last().pistonFacing)
		assertNull(translateCargoSlots(slots, loaded + (238 to slots[238].crate)))
		assertNull(translateCargoSlots(slots, loaded + (1252 to Vec3i.ZERO)))
		assertNull(translateCargoSlots(slots, emptyMap()))
	}

	@Test
	fun `stop works for active operations and physically verified interrupted loads`() {
		assertTrue(canStopCargo(OperationStatus.LOADING, OperationType.LOADING, verifiedLoad = false))
		assertTrue(canStopCargo(OperationStatus.UNLOADING, OperationType.UNLOADING, verifiedLoad = false))
		assertTrue(canStopCargo(OperationStatus.INTERRUPTED, OperationType.LOADING, verifiedLoad = true))
		assertTrue(canStopCargo(OperationStatus.REVIEW_REQUIRED, OperationType.LOADING, verifiedLoad = true))
		assertFalse(canStopCargo(OperationStatus.REVIEW_REQUIRED, OperationType.LOADING, verifiedLoad = false))
		assertFalse(canStopCargo(OperationStatus.REVIEW_REQUIRED, OperationType.UNLOADING, verifiedLoad = true))
		assertFalse(canStopCargo(OperationStatus.STOPPED, OperationType.LOADING, verifiedLoad = true))
	}

	@Test
	fun `eta changes only on progress and excludes downtime when a checkpoint is reattached`() {
		val timing = CargoProgressTiming(0L, CARGO_LOAD_INTERVAL_NANOS)
		timing.recordProgress(200_000_000L, 1)
		assertEquals(202_600L, timing.remainingMillis(1_013))
		repeat(20) { assertEquals(202_600L, timing.remainingMillis(1_013)) }
		timing.recordProgress(400_000_000L, 1)
		assertEquals(202_400L, timing.remainingMillis(1_012))

		val recoveredAt = 2_000_000_000_000L
		val recovered = CargoProgressTiming(recoveredAt, CARGO_LOAD_INTERVAL_NANOS)
		assertEquals(168_666L, recovered.remainingMillis(1_012))
		recovered.recordProgress(recoveredAt + 200_000_000L, 1)
		assertEquals(202_200L, recovered.remainingMillis(1_011))
		assertNull(recovered.remainingMillis(0))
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
	fun `loading places six crates per second when checkpoints arrive within two ticks`() {
		val cadence = CargoLoadCadence(0)
		var acknowledgedAt = 0L
		val placements = (1..1260).map {
			val now = acknowledgedAt + cadence.delayNanos(acknowledgedAt)
			cadence.placed(now)
			acknowledgedAt = now + 100_000_000L
			now
		}
		assertEquals(166_666_667L, placements.first())
		assertEquals(210_000L, TimeUnit.NANOSECONDS.toMillis(placements.last()))
		assertTrue(placements.windowed(7).all { it.last() - it.first() >= 1_000_000_000L })
	}

	@Test
	fun `loading discards missed time after a delayed checkpoint`() {
		val cadence = CargoLoadCadence(0)
		cadence.placed(CARGO_LOAD_INTERVAL_NANOS)
		val delayedAcknowledgement = 5_000_000_000L
		assertEquals(0L, cadence.delayNanos(delayedAcknowledgement))
		cadence.placed(delayedAcknowledgement)
		assertEquals(CARGO_LOAD_INTERVAL_NANOS, cadence.delayNanos(delayedAcknowledgement))
	}

	@Test
	fun `loading keeps its deadline through small delays and enforces six in a rolling second`() {
		val cadence = CargoLoadCadence(0)
		val firstPlacement = CARGO_LOAD_INTERVAL_NANOS + 10_000_000L
		cadence.placed(firstPlacement)
		for (position in 2L..6L) {
			val deadline = position * CARGO_LOAD_INTERVAL_NANOS
			assertEquals(0L, cadence.delayNanos(deadline))
			cadence.placed(deadline)
		}
		val seventhDeadline = 7 * CARGO_LOAD_INTERVAL_NANOS
		assertEquals(firstPlacement + 1_000_000_000L - seventhDeadline, cadence.delayNanos(seventhDeadline))
		assertEquals(0L, cadence.delayNanos(firstPlacement + 1_000_000_000L))
	}

	@Test
	fun `a delayed HUD sample can show seven while physical placements stay within six per second`() {
		val cadence = CargoLoadCadence(0)
		val placements = (1L..12L).map { index ->
			val now = index * CARGO_LOAD_INTERVAL_NANOS
			assertEquals(0L, cadence.delayNanos(now))
			assertTrue(cadence.placed(now) <= 6)
			now
		}
		val firstDisplay = 150_000_000L
		val nextDisplay = firstDisplay + 1_050_000_000L
		assertEquals(7, placements.count { it > firstDisplay && it <= nextDisplay })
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
