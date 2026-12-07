package net.horizonsend.ion.server.features.economy.cargotrade

import com.destroystokyo.paper.event.server.ServerTickEndEvent
import com.google.common.cache.CacheBuilder
import net.horizonsend.ion.common.database.Oid
import net.horizonsend.ion.common.database.schema.economy.CityNPC
import net.horizonsend.ion.common.database.schema.economy.CargoCrateShipment
import net.horizonsend.ion.common.database.schema.economy.JumpFreighterCargoOperation as CargoOperationData
import net.horizonsend.ion.common.database.schema.starships.PlayerStarshipData
import net.horizonsend.ion.common.database.schema.starships.StarshipData
import net.horizonsend.ion.common.extensions.userError
import net.horizonsend.ion.server.IonServer
import net.horizonsend.ion.server.core.IonServerComponent
import net.horizonsend.ion.server.features.economy.city.CityNPCs
import net.horizonsend.ion.server.features.economy.city.TradeCityData
import net.horizonsend.ion.server.features.economy.city.TradeNpcLookup
import net.horizonsend.ion.server.features.cache.trade.CargoCrates
import net.horizonsend.ion.server.features.economy.cargotrade.ShipmentManager.getShipmentItemId
import net.horizonsend.ion.server.features.gui.GuiText
import net.horizonsend.ion.server.features.starship.EVENT_SHIP_PERMISSION
import net.horizonsend.ion.server.features.starship.hasFreightCapacity
import net.horizonsend.ion.server.features.starship.active.ActiveStarship
import net.horizonsend.ion.server.features.starship.active.ActiveStarships
import net.horizonsend.ion.server.features.starship.active.ActiveControlledStarship
import net.horizonsend.ion.server.features.starship.event.StarshipPilotedEvent
import net.horizonsend.ion.server.features.starship.event.StarshipReleaseEvent
import net.horizonsend.ion.server.features.starship.event.StarshipUnpilotEvent
import net.horizonsend.ion.server.features.starship.event.movement.StarshipRotateEvent
import net.horizonsend.ion.server.features.starship.event.movement.StarshipTranslateEvent
import net.horizonsend.ion.server.features.multiblock.entity.type.ProgressMultiblock
import net.horizonsend.ion.server.features.multiblock.type.starship.CargoPlacerMultiblock
import net.horizonsend.ion.server.features.starship.event.StarshipActivatedEvent
import net.horizonsend.ion.server.features.starship.event.StarshipDeactivatedEvent
import net.horizonsend.ion.server.gui.invui.utils.buttons.makeGuiButton
import net.horizonsend.ion.server.gui.invui.utils.setTitle
import net.horizonsend.ion.server.miscellaneous.registrations.persistence.NamespacedKeys
import net.horizonsend.ion.server.miscellaneous.utils.Tasks
import net.horizonsend.ion.server.miscellaneous.utils.isPilot
import net.horizonsend.ion.server.miscellaneous.utils.msg
import net.horizonsend.ion.server.miscellaneous.utils.coordinates.Vec3i
import net.horizonsend.ion.server.miscellaneous.utils.coordinates.blockKey
import net.horizonsend.ion.server.miscellaneous.utils.getBlockIfLoaded
import net.horizonsend.ion.server.miscellaneous.utils.getBlockTypeSafe
import net.horizonsend.ion.server.miscellaneous.utils.getFacing
import net.horizonsend.ion.server.miscellaneous.utils.isShulkerBox
import net.horizonsend.ion.server.miscellaneous.utils.slPlayerId
import net.kyori.adventure.text.Component.text
import net.kyori.adventure.text.Component.empty
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.block.Sign
import org.bukkit.block.sign.Side
import org.bukkit.block.ShulkerBox
import org.bukkit.block.data.type.Piston
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.persistence.PersistentDataType
import org.bukkit.scheduler.BukkitTask
import xyz.xenondevs.invui.gui.Gui
import xyz.xenondevs.invui.window.Window
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.Base64
import java.util.UUID

/**
 * Runs shipment operations for the Cargo Placer terminal and the ship's own cargo slots.
 */
object JumpFreighterCargoAutomation : IonServerComponent() {
	private const val DISPLAY_INTERVAL_NANOS = 1_000_000_000L
	private val loadingCadence = CacheBuilder.newBuilder().expireAfterAccess(1, TimeUnit.MINUTES)
		.build<Oid<*>, CargoLoadCadence>()
	private val ACTIVE_STATUSES = setOf(OperationStatus.LOADING, OperationStatus.UNLOADING)
	private val ACTIVE_STATUS_NAMES = ACTIVE_STATUSES.mapTo(mutableSetOf()) { it.name }
	private val integrations = ConcurrentHashMap<Oid<*>, CargoIntegration>()
	private val operationStates = ConcurrentHashMap<Oid<*>, CargoOperationData>()
	private val operations = ConcurrentHashMap<Oid<*>, CargoOperationSnapshot>()
	private val runtimes = ConcurrentHashMap<Oid<*>, RuntimeOperation>()
	private val pendingOperations = mutableMapOf<Oid<*>, UUID>()
	private val panels = ConcurrentHashMap<Oid<*>, MutableSet<Gui>>()
	private var dbWriter = newDbWriter()
	private var ticker: BukkitTask? = null
	private var initialized = false
	private val hudPilots = mutableMapOf<Oid<*>, Player>()
	private var nextDisplayAt = 0L
	private val reconcilingStops = mutableSetOf<Oid<*>>()
	private val checkingRecoveries = mutableMapOf<Oid<*>, ActiveControlledStarship>()
	private val reattachingLoads = mutableSetOf<Oid<*>>()
	private val chunkTickets = mutableMapOf<LoadChunk, Pair<Int, Boolean>>()
	private val loadTickets = mutableMapOf<Oid<*>, Set<LoadChunk>>()

	private data class LoadChunk(val world: World, val x: Int, val z: Int)

	enum class OperationType { LOADING, UNLOADING }
	enum class OperationStatus { IDLE, LOADING, UNLOADING, STOPPED, COMPLETED, FAILED, INTERRUPTED, REVIEW_REQUIRED }

	data class CargoSlot(val piston: Vec3i, val crate: Vec3i, val pistonFacing: BlockFace)
	data class CargoOperationSnapshot(
		val type: OperationType,
		val status: OperationStatus,
		val processed: Int,
		val total: Int,
		val remainingMillis: Long?
	) {
		val percent: Int get() = if (total <= 0) 0 else (processed * 100 / total).coerceIn(0, 100)
	}
	private data class RuntimeOperation(
		val ship: ActiveControlledStarship,
		val integration: CargoIntegration,
		val state: CargoOperationData,
		val items: List<ItemStack>,
		val slots: List<CargoSlot>,
		val importSession: ShipmentManager.JumpFreighterImportSession? = null,
		var ready: Boolean = true,
		var placedCrates: Int = 0,
		var peakPlacementsInSecond: Int = 0,
		val timing: CargoProgressTiming = CargoProgressTiming(
			System.nanoTime(),
			if (state.operationType == OperationType.LOADING.name) CARGO_LOAD_INTERVAL_NANOS else 0L
		)
	)

	override fun onEnable() {
		if (dbWriter.isShutdown) dbWriter = newDbWriter()
		Tasks.async {
			val savedOperations = runCatching { CargoOperationData.all() }.getOrElse {
				log.error("Unable to load freight operation checkpoints; cargo automation is unavailable", it)
				return@async
			}
			savedOperations.forEach { saved ->
				val key = saved.shipId
				if (saved.status == OperationStatus.UNLOADING.name) {
					// Imported crates are never replayed after a restart; any unprocessed crates remain in their slots.
					saved.status = if (saved.unsettledDeliveries.isEmpty()) OperationStatus.FAILED.name else OperationStatus.REVIEW_REQUIRED.name
					saved.updatedAtMillis = System.currentTimeMillis()
					saved.queuedItems = emptyList()
					persist(saved)
				}
				if (saved.unsettledDeliveries.isNotEmpty()) {
					saved.status = OperationStatus.REVIEW_REQUIRED.name
					log.warn("Freight operation ${saved.operationId} has an unresolved payout: ${saved.unsettledDeliveries}")
				}
				operationStates[key] = saved
				val type = runCatching { OperationType.valueOf(saved.operationType) }.getOrNull() ?: return@forEach
				val status = runCatching { OperationStatus.valueOf(saved.status) }.getOrNull() ?: OperationStatus.FAILED
				operations[key] = CargoOperationSnapshot(type, status, saved.processed, saved.total, null)
			}
			Tasks.sync {
				initialized = true
				ActiveStarships.allControlledStarships().forEach(::recoverCargoPlacer)
				ticker = Tasks.syncRepeat(1L, 1L, ::tickOperations)
			}
		}
	}

	override fun onDisable() {
		ticker?.cancel()
		ticker = null
		initialized = false
		hudPilots.values.forEach { it.sendActionBar(empty()) }
		hudPilots.clear()
		// Persisted active work is recovered when its Jump Freighter multiblock registers again.
		runtimes.values.forEach { runtime ->
			runtime.importSession?.let { session ->
				session.halt()
				runtime.state.unsettledDeliveries = session.unsettledDeliveries()
				persist(runtime.state)
			}
		}
		runtimes.clear()
		loadingCadence.invalidateAll()
		loadTickets.keys.toList().forEach(::releaseLoadChunks)
		pendingOperations.clear()
		checkingRecoveries.clear()
		reattachingLoads.clear()
		dbWriter.shutdown()
		try {
			dbWriter.awaitTermination(5, TimeUnit.SECONDS)
		} catch (exception: InterruptedException) {
			Thread.currentThread().interrupt()
		}
	}

	private data class CargoIntegration(val chunks: Set<LoadChunk>, val sign: () -> Sign?) {
		fun isIntact(): Boolean = sign()?.let { CargoPlacerMultiblock.signMatchesStructure(it, loadChunks = false) } == true
	}

	private fun openControlUi(player: Player, ship: ActiveControlledStarship) {
		val integration = integrations[ship.dataId as Oid<*>]
		if (integration == null || !integration.isIntact()) {
			player.userError("Jump Freighter cargo controls are unavailable.")
			return
		}
		showUi(player, ship, integration)
	}

	fun openCargoPlacer(player: Player, ship: ActiveControlledStarship, sign: Sign) {
		if (!validateAccess(player, ship)) return
		if (!initialized) {
			player.userError("Cargo automation is unavailable while shipment data is loading.")
			return
		}
		// Keep progress and cancellation attached to the terminal that started the operation.
		if (runtimes[ship.dataId] == null && ship.dataId !in pendingOperations) {
			integrations[ship.dataId] = integrationFor(ship, sign)
		}
		updateDisplays(ship.dataId)
		openControlUi(player, ship)
	}

	private fun integrationFor(ship: ActiveControlledStarship, sign: Sign): CargoIntegration {
		val world = sign.world
		val position = Vec3i(sign.location)
		val facing = sign.getFacing()
		val chunks = (CargoPlacerMultiblock.requiredBlockPositions(sign) + position)
			.map { LoadChunk(world, it.x shr 4, it.z shr 4) }.toSet()
		return CargoIntegration(
			chunks = chunks,
			sign = {
				if (ship.world != world) null
				else (getBlockIfLoaded(world, position.x, position.y, position.z)?.state as? Sign)
					?.takeIf { CargoPlacerMultiblock.isOnShip(it, ship) && it.getFacing() == facing }
			}
		)
	}

	private fun discoverShipSlots(ship: ActiveControlledStarship): List<CargoSlot> = buildList {
		val world = ship.world
		ship.iterateBlocks { x, y, z ->
			if (getBlockTypeSafe(world, x, y, z) != Material.STICKY_PISTON) return@iterateBlocks
			val key = blockKey(x, y, z)
			if (ship.carriedShips.values.any { key in it }) return@iterateBlocks
			val block = getBlockIfLoaded(world, x, y, z) ?: return@iterateBlocks
			val piston = block.blockData as? Piston ?: return@iterateBlocks
			if (piston.isExtended) return@iterateBlocks
			val facing = piston.facing
			val crate = Vec3i(x + facing.modX, y + facing.modY, z + facing.modZ)
			if (crate.y !in 0 until world.maxHeight || !world.isChunkLoaded(crate.x shr 4, crate.z shr 4)) return@iterateBlocks
			add(CargoSlot(Vec3i(x, y, z), crate, facing))
		}
	}

	@EventHandler
	fun onShipActivated(event: StarshipActivatedEvent) {
		(event.starship as? ActiveControlledStarship)?.let(::recoverCargoPlacer)
	}

	@EventHandler
	fun onShipDeactivated(event: StarshipDeactivatedEvent) {
		val ship = event.starship as? ActiveControlledStarship ?: return
		val key = ship.dataId
		pendingOperations.remove(key)
		checkingRecoveries.remove(key, ship)
		val runtime = runtimes[key]
		if (runtime?.state?.operationType == OperationType.LOADING.name && !ship.isExploding) interruptLoading(key)
		else if (runtime != null) failOperation(key, reviewLoading = true)
		integrations.remove(key)
		panels.remove(key)
	}

	@EventHandler
	fun onShipPiloted(event: StarshipPilotedEvent) {
		recoverCargoPlacer(event.starship)
		updateDisplays(event.starship.dataId)
	}

	private fun recoverCargoPlacer(ship: ActiveControlledStarship) {
		if (!initialized || !hasFreightCapacity(ship.type.name, canTestEventShips = true) ||
			runtimes.containsKey(ship.dataId) || ship.dataId in reattachingLoads
		) return
		val key = ship.dataId
		val state = operationStates[key] ?: return
		if (state.status != OperationStatus.LOADING.name && state.status != OperationStatus.INTERRUPTED.name) return
		if (checkingRecoveries[key] === ship) return
		var found: Sign? = null
		ship.iterateBlocks { x, y, z ->
			if (found != null || getBlockTypeSafe(ship.world, x, y, z)?.name?.endsWith("_WALL_SIGN") != true) return@iterateBlocks
			val candidate = getBlockIfLoaded(ship.world, x, y, z)?.state as? Sign ?: return@iterateBlocks
			if (CargoPlacerMultiblock.isOnShip(candidate, ship) && CargoPlacerMultiblock.signMatchesStructure(candidate, loadChunks = false)) {
				found = candidate
			}
		}
		val sign = found
		if (sign == null) {
			interruptLoading(key)
			return
		}
		val integration = integrationFor(ship, sign)
		checkingRecoveries[key] = ship
		Tasks.async {
			val validShipment = validRecoveryShipment(state)
			Tasks.sync {
				if (!checkingRecoveries.remove(key, ship)) return@sync
				if (ActiveStarships[key] !== ship || operationStates[key] !== state || runtimes.containsKey(key)) return@sync
				if (state.status != OperationStatus.LOADING.name && state.status != OperationStatus.INTERRUPTED.name) return@sync
				if (!validShipment || !recoverLoading(ship, integration, state)) interruptLoading(key)
			}
		}
	}

	fun operationState(ship: ActiveControlledStarship): CargoOperationSnapshot? = operations[ship.dataId as Oid<*>]

	internal fun describeOperation(key: Oid<*>): String = operationStates[key]?.let {
		"operation=${it.operationId} type=${it.operationType} status=${it.status} progress=${it.processed}/${it.total}"
	} ?: "operation=none"

	internal fun debugStatus(player: Player) {
		if (!FreightDebug.checkAccess(player)) return
		val ship = ActiveStarships.findByPilot(player) ?: return player.userError("Pilot the affected ship first.")
		if (!validateAccess(player, ship)) return
		val intact = integrations[ship.dataId]?.isIntact()
		player.sendMessage(text("Ship ${ship.dataId} ${describeOperation(ship.dataId)} terminalIntact=${intact ?: "unbound"}"))
	}

	internal fun debugInvalidate(player: Player) {
		if (!FreightDebug.checkAccess(player)) return
		val ship = ActiveStarships.findByPilot(player) ?: return player.userError("Pilot the affected ship first.")
		if (!validateAccess(player, ship)) return
		val runtime = runtimes[ship.dataId] ?: return player.userError("Start loading or unloading before simulating damage.")
		checkTerminal(ship.dataId, runtime, intact = false)
		player.sendMessage(text("Simulated Cargo Placer invalidation on ship ${ship.dataId}. ${describeOperation(ship.dataId)}"))
	}

	internal fun canUseFreightShipType(player: Player, type: String): Boolean =
		hasFreightCapacity(type, player.hasPermission(EVENT_SHIP_PERMISSION))

	fun availableSlotCount(player: Player, ship: ActiveControlledStarship): Int {
		if (!canUseFreightShipType(player, ship.type.name) || ship.hasPendingMovement ||
			ship.isTeleporting || isOperationActive(ship) || operationNeedsReconciliation(ship.dataId)
		) return 0
		return availableSlots(ship, Int.MAX_VALUE).size
	}

	private fun availableSlots(ship: ActiveControlledStarship, requested: Int): List<CargoSlot> =
		reserveNonAdjacentSlots(emptyValidSlots(ship, discoverShipSlots(ship)), requested)

	fun canStartLoading(player: Player, ship: ActiveControlledStarship, count: Int): Boolean {
		val key = ship.dataId
		if (!initialized || operationNeedsReconciliation(key) || count <= 0 || ship.hasPendingMovement || ship.isTeleporting ||
			!validateAccess(player, ship) || isOperationActive(ship) || operationStates[key]?.status in ACTIVE_STATUS_NAMES
		) return false
		if (integrations[key]?.isIntact() != true) return false
		return availableSlots(ship, count).size == count
	}

	fun validateExportContext(player: Player, ship: ActiveControlledStarship, city: TradeCityData): Boolean {
		if (!validateAccess(player, ship) || ActiveStarships[ship.dataId] !== ship) return false
		return findNearbyNpc(player, CityNPC.Type.EXPORTER)?.territoryId == city.territoryId
	}

	/** Places crates only after the paid operation is saved. */
	fun beginLoading(player: Player, ship: ActiveControlledStarship, crateItem: ItemStack, count: Int, onPersisted: (Boolean) -> Unit): Boolean {
		if (!canStartLoading(player, ship, count)) return false
		val shipmentId = getShipmentItemId(crateItem) ?: return false

		val key = ship.dataId
		val integration = integrations[key] ?: return false
		val slots = availableSlots(ship, count)
		if (slots.size != count) return false
		val items = listOf(crateItem.clone())
		val now = System.currentTimeMillis()
		val state = CargoOperationData(
			shipId = ship.data._id as Oid<StarshipData>,
			owner = player.slPlayerId,
			operationType = OperationType.LOADING.name,
			status = OperationStatus.LOADING.name,
			processed = 0,
			total = count,
			startedAtMillis = now,
			updatedAtMillis = now,
			slotKeys = slots.map(::encodeSlot),
			queuedItems = items.map { Base64.getEncoder().encodeToString(it.serializeAsBytes()) },
			shipmentId = shipmentId,
			loadWorldId = ship.world.uid.toString(),
			loadComputerKey = ship.data.blockKey
		)
		val existing = operationStates[key]
		if (operations[key]?.status in ACTIVE_STATUSES) return false
		if (existing != null && existing.status in ACTIVE_STATUS_NAMES) return false
		if (!retainLoadChunks(ship, integration, slots)) return false
		operationStates[key] = state
		val runtime = RuntimeOperation(ship, integration, state, items, slots, ready = false)
		runtimes[key] = runtime
		operations[key] = snapshot(state)
		val persistedState = state.copy(slotKeys = state.slotKeys.toList(), queuedItems = state.queuedItems.toList())
		try {
			dbWriter.execute {
				val saved = runCatching { CargoOperationData.save(persistedState) }.recoverCatching {
					// A lost write acknowledgement can still mean that MongoDB accepted the queue.
					log.error("Unable to confirm cargo loading checkpoint ${state.operationId}", it)
					check(CargoOperationData.getForShip(persistedState.shipId)?.operationId == persistedState.operationId)
				}.isSuccess
				Tasks.sync {
					if (runtimes[key] === runtime) {
						if (saved) runtime.ready = true
						else failOperation(key, reviewLoading = true)
					}
					onPersisted(saved)
				}
			}
		} catch (exception: Throwable) {
			log.error("Unable to queue Jump Freighter cargo loading persistence for ${ship.dataId}", exception)
			failOperation(key, reviewLoading = false)
			return false
		}
		runCatching { updateDisplays(key) }.onFailure { log.error("Unable to update cargo displays for ${ship.dataId}", it) }
		return true
	}

	private fun requiredChunks(ship: ActiveControlledStarship, integration: CargoIntegration, slots: List<CargoSlot>): Set<LoadChunk> {
		val world = ship.world
		return buildSet {
			addAll(integration.chunks)
			for (slot in slots) {
				for (x in slotChunkRange(slot.crate.x)) for (z in slotChunkRange(slot.crate.z)) {
					add(LoadChunk(world, x, z))
				}
			}
		}
	}

	private fun slotChunkRange(coordinate: Int): IntRange = ((coordinate - 1) shr 4)..((coordinate + 1) shr 4)

	private fun cargoSlotChunksLoaded(world: World, slot: CargoSlot): Boolean {
		for (x in slotChunkRange(slot.crate.x)) for (z in slotChunkRange(slot.crate.z)) {
			if (!world.isChunkLoaded(x, z)) return false
		}
		return true
	}

	private fun retainLoadChunks(ship: ActiveControlledStarship, integration: CargoIntegration, slots: List<CargoSlot>): Boolean {
		val chunks = requiredChunks(ship, integration, slots)
		if (chunks.any { !it.world.isChunkLoaded(it.x, it.z) }) return false
		val retained = linkedSetOf<LoadChunk>()
		loadTickets[ship.dataId] = retained
		return runCatching {
			for (chunk in chunks) {
				val previous = chunkTickets[chunk]
				val added = previous?.second ?: chunk.world.addPluginChunkTicket(chunk.x, chunk.z, IonServer)
				chunkTickets[chunk] = ((previous?.first ?: 0) + 1) to added
				retained += chunk
			}
		}.onFailure {
			releaseLoadChunks(ship.dataId)
			log.error("Could not retain freight chunks for ${ship.dataId}", it)
		}.isSuccess
	}

	private fun releaseLoadChunks(key: Oid<*>) {
		loadTickets.remove(key)?.forEach { chunk ->
			val (count, owned) = chunkTickets[chunk] ?: return@forEach
			if (count > 1) chunkTickets[chunk] = (count - 1) to owned
			else {
				chunkTickets.remove(chunk)
				if (owned) runCatching { chunk.world.removePluginChunkTicket(chunk.x, chunk.z, IonServer) }
					.onFailure { log.warn("Unable to release freight chunk ticket for $chunk", it) }
			}
		}
	}

	private fun loadCanBeVerified(ship: ActiveControlledStarship, state: CargoOperationData): Boolean =
		!state.pendingForfeiture && state.unsettledDeliveries.isEmpty() && !ship.hasPendingMovement &&
			!ship.isTeleporting && !ship.isExploding && ship.dataId == state.shipId

	private fun verifiedLoadProgress(
		ship: ActiveControlledStarship,
		integration: CargoIntegration,
		state: CargoOperationData,
		slots: List<CargoSlot>,
		checkSavedLocation: Boolean = true
	): Int? {
		val shipmentId = state.shipmentId ?: return null
		if (!loadCanBeVerified(ship, state) || slots.size != state.total || slots.distinctBy { it.crate }.size != slots.size ||
			requiredChunks(ship, integration, slots).any { !it.world.isChunkLoaded(it.x, it.z) }
		) return null
		if (checkSavedLocation &&
			((state.loadWorldId != null && state.loadWorldId != ship.world.uid.toString()) ||
				(state.loadComputerKey != null && state.loadComputerKey != ship.data.blockKey) ||
				(state.loadWorldId == null && state.processed == 0))
		) return null

		val placed = slots.mapIndexed { index, slot ->
			if (!ship.contains(slot.piston.x, slot.piston.y, slot.piston.z)) return null
			val box = blockAt(ship, slot.crate)?.state as? ShulkerBox ?: return@mapIndexed false
			val data = box.persistentDataContainer
			if (data.get(NamespacedKeys.CARGO_CRATE, PersistentDataType.STRING) != shipmentId) return@mapIndexed false
			if (data.get(NamespacedKeys.CARGO_DELIVERY_TOKEN, PersistentDataType.STRING) != "${state.operationId}:$index") return null
			true
		}
		return reconcileLoadProgress(state.processed, placed)
	}

	private data class AboardLoad(val processed: Int, val crates: Map<Int, Vec3i>)

	private fun verifiedAboardLoad(ship: ActiveControlledStarship, state: CargoOperationData): AboardLoad? {
		val shipmentId = state.shipmentId ?: return null
		if (!loadCanBeVerified(ship, state) || state.processed !in 0..state.total) return null
		val tagPrefix = "${state.operationId}:"
		val crates = mutableMapOf<Int, Vec3i>()
		ship.iterateBlocks { x, y, z ->
			val type = getBlockTypeSafe(ship.world, x, y, z) ?: return null
			if (!type.isShulkerBox) return@iterateBlocks
			val box = (getBlockIfLoaded(ship.world, x, y, z)?.state as? ShulkerBox) ?: return null
			val data = box.persistentDataContainer
			if (data.get(NamespacedKeys.CARGO_CRATE, PersistentDataType.STRING) != shipmentId) return@iterateBlocks
			val token = data.get(NamespacedKeys.CARGO_DELIVERY_TOKEN, PersistentDataType.STRING) ?: return null
			val index = token.removePrefix(tagPrefix).toIntOrNull() ?: return null
			if (token != "$tagPrefix$index" || index !in 0 until state.total || crates.put(index, Vec3i(x, y, z)) != null) return null
		}
		if (crates.isEmpty()) return null
		val actual = reconcileLoadProgress(state.processed, List(state.total, crates::containsKey)) ?: return null
		return AboardLoad(actual, crates)
	}

	private fun validRecoveryShipment(state: CargoOperationData): Boolean {
		val shipmentId = state.shipmentId ?: return false
		val shipment = runCatching { CargoCrateShipment.getByItemId(shipmentId) }
			.onFailure { log.error("Unable to verify loading recovery for ${state.operationId}", it) }.getOrNull() ?: return false
		return shipment.totalCrates == state.total && shipment.player == state.owner &&
			shipment.soldCrates == 0 && shipment.forfeitedCrates == 0 && shipment.expireTime.time > System.currentTimeMillis()
	}

	private fun recoverLoading(
		ship: ActiveControlledStarship,
		integration: CargoIntegration,
		state: CargoOperationData,
		allowTranslation: Boolean = false,
		onSaved: ((Boolean) -> Unit)? = null
	): Boolean {
		val key = ship.dataId
		if (runtimes.containsKey(key) || !integration.isIntact()) return false
		val savedSlots = state.slotKeys.mapNotNull(::decodeSlot)
		val originalProgress = verifiedLoadProgress(ship, integration, state, savedSlots)
		val (actual, slots) = if (originalProgress != null) {
			originalProgress to savedSlots
		} else {
			if (!allowTranslation) return false
			val aboard = verifiedAboardLoad(ship, state) ?: return false
			val translated = translateCargoSlots(savedSlots, aboard.crates) ?: return false
			if (verifiedLoadProgress(ship, integration, state, translated, checkSavedLocation = false) != aboard.processed) return false
			aboard.processed to translated
		}
		val items = runCatching {
			state.queuedItems.map { ItemStack.deserializeBytes(Base64.getDecoder().decode(it)) }
		}.getOrNull() ?: return false
		if ((items.size != 1 && items.size != state.total) || items.any { getShipmentItemId(it) != state.shipmentId }) return false
		if (emptyValidSlots(ship, slots.drop(actual)).size != slots.size - actual) return false
		if (!retainLoadChunks(ship, integration, slots)) return false

		state.processed = actual
		state.slotKeys = slots.map(::encodeSlot)
		state.loadWorldId = ship.world.uid.toString()
		state.loadComputerKey = ship.data.blockKey
		state.status = OperationStatus.LOADING.name
		state.updatedAtMillis = System.currentTimeMillis()
		slots.take(actual).forEach { slot -> ship.blocks.add(blockKey(slot.crate.x, slot.crate.y, slot.crate.z)) }
		if (actual > 0) ship.calculateHitbox()
		integrations[key] = integration
		val runtime = RuntimeOperation(ship, integration, state, items, slots, ready = false)
		runtimes[key] = runtime
		operations[key] = snapshot(state)
		persist(state) { saved ->
			if (runtimes[key] !== runtime) return@persist
			if (saved) runtime.ready = true else failOperation(key, reviewLoading = true)
			onSaved?.invoke(saved)
		}
		runCatching { updateDisplays(key) }.onFailure { log.warn("Unable to refresh freight displays for $key", it) }
		return true
	}

	private fun interruptLoading(key: Oid<*>) {
		val state = operationStates[key] ?: return
		if (!interruptPaidLoad(state, System.currentTimeMillis())) return
		val runtime = runtimes.remove(key)
		operations[key] = snapshot(state)
		persist(state)
		releaseLoadChunks(key)
		if (runtime != null && state.processed > 0) {
			runCatching { runtime.ship.calculateHitbox() }.onFailure { log.warn("Unable to update ship hitbox after interrupting freight on $key", it) }
		}
		runCatching { updateDisplays(key, clearHud = true) }.onFailure { log.warn("Unable to refresh freight displays for $key", it) }
	}

	private fun showUi(player: Player, ship: ActiveControlledStarship, integration: CargoIntegration) {
		val key = ship.dataId
		val gui = Gui.normal()
			.setStructure(". . . . . . . . .", ". . . . . . . . .", ". . . . . . . . .")
			.addIngredient('.', ItemStack(Material.GRAY_STAINED_GLASS_PANE))
			.build()
		gui.setItem(4, statusButton(key))
		gui.setItem(11, text("IMPORT", NamedTextColor.GREEN).toItemStack(Material.HOPPER).makeGuiButton { _, viewer ->
			if (!revalidate(viewer, ship)) return@makeGuiButton
			val importer = findNearbyNpc(viewer, CityNPC.Type.IMPORTER, reportFailure = true) ?: return@makeGuiButton
			startUnloading(viewer, ship, integration, importer)
		})
		gui.setItem(13, text("EXPORT", NamedTextColor.GOLD).toItemStack(Material.CHEST).makeGuiButton { _, viewer ->
			if (!revalidate(viewer, ship)) return@makeGuiButton
			val exporter = findNearbyNpc(viewer, CityNPC.Type.EXPORTER, reportFailure = true) ?: return@makeGuiButton
			if (!validateExportContext(viewer, ship, exporter)) {
				viewer.userError("The exporter could not be validated for this ship.")
				return@makeGuiButton
			}
			ShipmentManager.openJumpFreighterShipmentSelectMenu(viewer, exporter, ship)
		})
		gui.setItem(15, text("STOP", NamedTextColor.RED).toItemStack(Material.BARRIER).makeGuiButton { _, viewer ->
			val piloted = ActiveStarships.findByPilot(viewer)
			if (piloted?.dataId != key) {
				viewer.userError("Pilot this ship to stop its cargo operation.")
				return@makeGuiButton
			}
			if (stop(piloted, viewer)) viewer.closeInventory()
		})
		val title = GuiText("").add(text("${ship.type.displayName} Cargo"), line = -1).build()
		val shipPanels = panels.computeIfAbsent(key) { ConcurrentHashMap.newKeySet() }
		shipPanels.add(gui)
		Window.single().setViewer(player).setGui(gui).setTitle(title).addCloseHandler {
			shipPanels.remove(gui)
			if (shipPanels.isEmpty()) panels.remove(key, shipPanels)
		}.build().open()
	}

	private fun statusButton(key: Oid<*>): xyz.xenondevs.invui.item.Item {
		val operation = operations[key]
		val status = operation?.status ?: OperationStatus.IDLE
		val processed = operation?.processed ?: 0
		val total = operation?.total ?: 0
		val percent = operation?.percent ?: 0
		val bar = "[" + "█".repeat(percent / 10) + "░".repeat(10 - percent / 10) + "]"
		val remain = operation?.remainingMillis?.let(::formatTime) ?: "--:--"
		val name = when (status) {
			OperationStatus.LOADING -> "Export / Loading"
			OperationStatus.UNLOADING -> "Import / Unloading"
			OperationStatus.REVIEW_REQUIRED -> "Needs staff review"
			else -> status.name.lowercase().replaceFirstChar(Char::uppercaseChar)
		}
		val item = text("$name · $percent%", NamedTextColor.AQUA).toItemStack(Material.BARREL)
		item.editMeta { meta ->
			meta.lore(listOf(text(bar), text("$processed / $total crates"), text("$remain remaining")))
		}
		return item.makeGuiButton { _, viewer -> viewer.msg("&b$bar $percent% &7($processed/$total crates) &8| &7$remain remaining") }
	}

	private fun validateAccess(player: Player, ship: ActiveControlledStarship): Boolean {
		if (!canUseFreightShipType(player, ship.type.name)) {
			player.userError("Automated cargo is not available on this ship type.")
			return false
		}
		val hasPermission = when (val data = ship.data) {
			is PlayerStarshipData -> data.isPilot(player)
			else -> ship.playerPilot == player
		}
		if (!hasPermission || ship.playerPilot != player) {
			player.userError("You are not authorized to operate this ship.")
			return false
		}
		return true
	}

	private fun revalidate(player: Player, original: ActiveControlledStarship): Boolean {
		val ship = ActiveStarships[original.dataId] as? ActiveControlledStarship
		if (ship == null || ship !== original || !validateAccess(player, ship) || integrations[ship.dataId]?.isIntact() != true) {
			player.closeInventory()
			return false
		}
		return true
	}

	private fun findNearbyNpc(player: Player, type: CityNPC.Type, reportFailure: Boolean = false): TradeCityData? =
		when (val lookup = CityNPCs.findNearbyTradeNpc(player.location, type)) {
			is TradeNpcLookup.Found -> lookup.city
			is TradeNpcLookup.Unavailable -> {
				if (reportFailure) player.userError(lookup.message(type))
				null
			}
		}

	private fun importerAvailable(city: TradeCityData, player: Player): Boolean =
		player.isOnline && CityNPCs.isTradeNpcAvailable(player.location, CityNPC.Type.IMPORTER, city.territoryId)

	private fun startUnloading(player: Player, ship: ActiveControlledStarship, integration: CargoIntegration, importer: TradeCityData) {
		val key = ship.dataId
		if (!initialized || operationNeedsReconciliation(key) || ship.hasPendingMovement || ship.isTeleporting ||
			isOperationActive(ship) || operationStates[key]?.status in ACTIVE_STATUS_NAMES
		) {
			player.userError("This ship cannot start an import while moving or while a cargo operation is active or unresolved.")
			return
		}
		val request = UUID.randomUUID()
		pendingOperations[key] = request
		val candidates = discoverShipSlots(ship).mapNotNull { slot ->
			if (!ship.contains(slot.crate.x, slot.crate.y, slot.crate.z)) return@mapNotNull null
			if (!occupiedSlotValid(ship, slot)) return@mapNotNull null
			val item = readCrate(ship, slot) ?: return@mapNotNull null
			if (getShipmentItemId(item) == null) return@mapNotNull null
			item to slot
		}.distinctBy { (_, slot) -> slot.crate }
		if (candidates.isEmpty()) {
			pendingOperations.remove(key, request)
			player.userError("There are no eligible shipment crates for ${importer.displayName} aboard this ship.")
			return
		}
		val sources = candidates.map { (item, slot) ->
			val id = getShipmentItemId(item)!!
			ShipmentManager.CargoImportSource(
				slotKey = encodeSlot(slot),
				item = { readCrate(ship, slot)?.takeIf { occupiedSlotValid(ship, slot) && getShipmentItemId(it) == id } },
				slotToken = { deliveryToken(ship, slot, id) },
				removeAfterImport = {
					Tasks.checkMainThread()
					val crateKey = blockKey(slot.crate.x, slot.crate.y, slot.crate.z)
					val crateBlock = blockAt(ship, slot.crate)
					if (ship.hasPendingMovement || crateBlock == null || crateKey !in ship.blocks ||
						readCrate(ship, slot) == null || !occupiedSlotValid(ship, slot) ||
						!removeBoxedCargo(crateBlock, NamespacedKeys.CARGO_CRATE, id)
					) false
					else {
						ship.blocks.remove(crateKey)
						true
					}
				}
			)
		}
		ShipmentManager.prepareJumpFreighterImport(player, importer, sources, canContinue = {
			ActiveStarships[ship.dataId] === ship && player.world == ship.world && ship.playerPilot == player &&
				canUseFreightShipType(player, ship.type.name) && integration.isIntact() && importerAvailable(importer, player)
		}) { session, error ->
			if (pendingOperations[key] != request) return@prepareJumpFreighterImport
			if (session == null || session.total == 0) {
				pendingOperations.remove(key, request)
				if (player.isOnline) player.userError(error ?: "There are no eligible shipment crates for ${importer.displayName} aboard this ship.")
				return@prepareJumpFreighterImport
			}
			if (!player.isOnline || !revalidate(player, ship) || integrations[key] !== integration) {
				pendingOperations.remove(key, request)
				return@prepareJumpFreighterImport
			}
			val currentImporter = findNearbyNpc(player, CityNPC.Type.IMPORTER, reportFailure = true)
			if (currentImporter?.territoryId != importer.territoryId) {
				if (currentImporter != null) player.userError("The importer for ${importer.displayName} is no longer in range.")
				pendingOperations.remove(key, request)
				return@prepareJumpFreighterImport
			}
			val state = CargoOperationData(
				shipId = ship.data._id as Oid<StarshipData>, owner = player.slPlayerId,
				operationType = OperationType.UNLOADING.name, status = OperationStatus.UNLOADING.name,
				processed = 0, total = session.total, startedAtMillis = System.currentTimeMillis(),
				updatedAtMillis = System.currentTimeMillis(), slotKeys = session.slotKeys,
				destinationTerritory = importer.territoryId.toString()
			)
			if (operations[key]?.status in ACTIVE_STATUSES) {
				pendingOperations.remove(key, request)
				return@prepareJumpFreighterImport
			}
			operationStates[key] = state
			operations[key] = snapshot(state)
			val runtime = RuntimeOperation(ship, integration, state, emptyList(), emptyList(), session, ready = false)
			runtimes[key] = runtime
			pendingOperations.remove(key, request)
			persist(state) { saved ->
				if (runtimes[key] !== runtime) return@persist
				if (!saved) failOperation(key, false) else runtime.ready = true
			}
			runCatching { updateDisplays(key) }.onFailure { log.warn("Unable to refresh freight displays for $key", it) }
		}
	}

	private fun emptyValidSlots(ship: ActiveControlledStarship, slots: List<CargoSlot>): List<CargoSlot> = slots.filter { slot ->
		val piston = blockAt(ship, slot.piston) ?: return@filter false
		val crate = blockAt(ship, slot.crate) ?: return@filter false
		val data = piston.blockData as? Piston
		piston.type == Material.STICKY_PISTON && data != null && !data.isExtended && data.facing == slot.pistonFacing &&
			piston.getRelative(slot.pistonFacing) == crate && crate.type.isAir &&
			CrateRestrictions.validateCargoCratePlacement(piston, crate, loadedChunksOnly = true) == null
	}

	private fun occupiedSlotValid(ship: ActiveControlledStarship, slot: CargoSlot): Boolean {
		val piston = blockAt(ship, slot.piston) ?: return false
		val crate = blockAt(ship, slot.crate) ?: return false
		val data = piston.blockData as? Piston
		return piston.type == Material.STICKY_PISTON && data != null && !data.isExtended && data.facing == slot.pistonFacing &&
			piston.getRelative(slot.pistonFacing) == crate && crate.state is ShulkerBox &&
			CrateRestrictions.validateCargoCratePlacement(piston, crate, loadedChunksOnly = true) == null
	}


	private fun blockAt(ship: ActiveControlledStarship, pos: Vec3i) =
		getBlockIfLoaded(ship.world, pos.x, pos.y, pos.z)
	private fun encodeSlot(slot: CargoSlot) = "${slot.piston.x},${slot.piston.y},${slot.piston.z}|${slot.crate.x},${slot.crate.y},${slot.crate.z}|${slot.pistonFacing.name}"
	private fun decodeSlot(key: String): CargoSlot? = runCatching {
		val (piston, crate, face) = key.split('|')
		val p = piston.split(',').map(String::toInt)
		val c = crate.split(',').map(String::toInt)
		CargoSlot(Vec3i(p[0], p[1], p[2]), Vec3i(c[0], c[1], c[2]), BlockFace.valueOf(face))
	}.getOrNull()

	private fun placeCrate(ship: ActiveControlledStarship, slot: CargoSlot, item: ItemStack): Boolean {
		Tasks.checkMainThread()
		if (ship.hasPendingMovement || !ship.contains(slot.piston.x, slot.piston.y, slot.piston.z)) return false
		val crateBlock = blockAt(ship, slot.crate) ?: return false
		if (!crateBlock.type.isAir || emptyValidSlots(ship, listOf(slot)).isEmpty()) return false
		if (CargoCrates[item] == null || getShipmentItemId(item) == null) return false
		if (!placeBoxedCargo(crateBlock, slot.pistonFacing, item)) return false
		ship.blocks.add(blockKey(slot.crate.x, slot.crate.y, slot.crate.z))
		return true
	}

	private fun deliveryToken(ship: ActiveControlledStarship, slot: CargoSlot, shipmentId: String): String? {
		Tasks.checkMainThread()
		val box = blockAt(ship, slot.crate)?.state as? ShulkerBox ?: return null
		val data = box.persistentDataContainer
		if (data.get(NamespacedKeys.CARGO_CRATE, PersistentDataType.STRING) != shipmentId) return null
		val existing = data.get(NamespacedKeys.CARGO_DELIVERY_TOKEN, PersistentDataType.STRING)
		if (existing != null) return existing

		// Older and manually loaded crates acquire their token before the first import.
		val token = UUID.randomUUID().toString()
		data.set(NamespacedKeys.CARGO_DELIVERY_TOKEN, PersistentDataType.STRING, token)
		return token.takeIf { box.update(false, false) }
	}

	private fun readCrate(ship: ActiveControlledStarship, slot: CargoSlot): ItemStack? {
		val box = blockAt(ship, slot.crate)?.state as? ShulkerBox ?: return null
		if (CargoCrates[box] == null) return null
		val stack = ItemStack(box.type)
		val meta = stack.itemMeta as? BlockStateMeta ?: return null
		meta.blockState = box
		box.persistentDataContainer.copyTo(meta.persistentDataContainer, true)
		stack.itemMeta = meta
		return stack
	}

	private fun tickOperations() {
		val now = System.nanoTime()
		if (now >= nextDisplayAt) {
			nextDisplayAt = now + DISPLAY_INTERVAL_NANOS
			operationStates.forEach { (key, state) ->
				if (state.pendingForfeiture) reconcileStoppedLoading(key, state)
			}
			runtimes.forEach { (key, runtime) ->
				runCatching {
					// Detect damage even while waiting for Mongo. Ready operations check before their next crate.
					if (runtime.ready || checkTerminal(key, runtime)) updateDisplays(key)
				}.onFailure { log.warn("Unable to refresh freight status for $key", it) }
			}
		}
		runtimes.forEach(::processOperation)
	}

	@EventHandler(priority = EventPriority.MONITOR)
	fun onCargoLoadTickEnd(event: ServerTickEndEvent) {
		if (!initialized) return
		for ((key, runtime) in runtimes) {
			if (!runtime.ready || runtime.state.status != OperationStatus.LOADING.name) continue
			val cadence = loadingCadence.getIfPresent(key) ?: continue
			runCargoLoadBeforeNextTick(IonServer, event, cadence.delayNanos(System.nanoTime())) {
				if (runtimes[key] === runtime) processOperation(key, runtime)
			}
		}
	}

	private fun checkTerminal(key: Oid<*>, runtime: RuntimeOperation, intact: Boolean = runtime.integration.isIntact()): Boolean {
		if (intact) return true
		if (FreightDebug.isEnabled()) log.info("Cargo Placer invalidated on ship $key. ${describeOperation(key)}")
		if (runtime.state.operationType == OperationType.LOADING.name && !runtime.ship.isExploding) interruptLoading(key)
		else failOperation(key, reviewLoading = true)
		return false
	}

	private fun processOperation(key: Oid<*>, runtime: RuntimeOperation) {
		if (!runtime.ready) return
		try {
			if (ActiveStarships[runtime.ship.dataId] !== runtime.ship || runtime.ship.isExploding) {
				failOperation(key, reviewLoading = true)
				return
			}
			if (runtime.state.status == OperationStatus.UNLOADING.name) {
				if (!checkTerminal(key, runtime)) return
				val session = runtime.importSession
				if (session == null) {
					failOperation(key, false)
					return
				}
				if (session.processed >= session.total) {
					completeOperation(key, runtime)
					return
				}
				runtime.ready = false
				session.processNextAsync {
					if (runtimes[key] !== runtime) return@processNextAsync
					try {
						if (session.failed) {
							failOperation(key, false)
							return@processNextAsync
						}
						runtime.state.unsettledDeliveries = session.unsettledDeliveries()
						runtime.timing.recordProgress(System.nanoTime(), session.processed - runtime.state.processed)
						runtime.state.processed = session.processed
						runtime.state.updatedAtMillis = System.currentTimeMillis()
						operations[key] = snapshot(runtime.state)
						persist(runtime.state) { saved ->
							if (runtimes[key] !== runtime) return@persist
							if (!saved) failOperation(key, false)
							else if (session.processed >= session.total) completeOperation(key, runtime)
							else runtime.ready = true
						}
					} catch (exception: Throwable) {
						log.error("Unexpected error while finalizing Jump Freighter import ${runtime.state._id}", exception)
						failOperation(key, false)
					}
				}
				return
			}
			if (runtime.state.status != OperationStatus.LOADING.name) return
			if (runtime.state.processed >= runtime.state.total) {
				completeOperation(key, runtime)
				return
			}
			val now = System.nanoTime()
			val cadence = loadingCadence.get(key) { CargoLoadCadence(now) }
			if (cadence.delayNanos(now) > 0L) return
			if (!checkTerminal(key, runtime)) return
			val index = runtime.state.processed
			val slot = runtime.slots[index]
			if (!cargoSlotChunksLoaded(runtime.ship.world, slot)) {
				interruptLoading(key)
				return
			}
			val existing = readCrate(runtime.ship, slot)
			val alreadyPlaced = existing != null && getShipmentItemId(existing) == runtime.state.shipmentId &&
				existing.persistentDataContainer.get(NamespacedKeys.CARGO_DELIVERY_TOKEN, PersistentDataType.STRING) == "${runtime.state.operationId}:$index"
			val item = (runtime.items.singleOrNull() ?: runtime.items[index]).clone().also {
				it.editPersistentDataContainer { data ->
					data.set(NamespacedKeys.CARGO_DELIVERY_TOKEN, PersistentDataType.STRING, "${runtime.state.operationId}:$index")
				}
			}
			if (!alreadyPlaced && (existing != null || !placeCrate(runtime.ship, slot, item))) {
				log.warn("Jump Freighter cargo slot became invalid for ship ${runtime.ship.dataId}; stopping loading safely")
				failOperation(key, reviewLoading = true)
				return
			}
			val placedAt = System.nanoTime()
			if (alreadyPlaced) {
				runtime.ship.blocks.add(blockKey(slot.crate.x, slot.crate.y, slot.crate.z))
			} else {
				runtime.placedCrates++
				runtime.peakPlacementsInSecond = maxOf(runtime.peakPlacementsInSecond, cadence.placed(placedAt))
			}
			runtime.timing.recordProgress(placedAt, 1)
			runtime.state.processed++
			runtime.state.updatedAtMillis = System.currentTimeMillis()
			operations[key] = snapshot(runtime.state)
			runtime.ready = false
			persist(runtime.state) { saved ->
				if (runtimes[key] !== runtime) return@persist
				if (!saved) failOperation(key, reviewLoading = true)
				else if (runtime.state.processed >= runtime.state.total) completeOperation(key, runtime)
				else runtime.ready = true
			}
		} catch (exception: Throwable) {
			log.error("Unexpected error while processing Jump Freighter operation ${runtime.state._id}", exception)
			if (runtimes[key] === runtime) failOperation(key, reviewLoading = true)
		}
	}

	private fun completeOperation(key: Oid<*>, runtime: RuntimeOperation) {
		runtime.state.status = OperationStatus.COMPLETED.name
		runtime.state.queuedItems = emptyList()
		runtime.state.updatedAtMillis = System.currentTimeMillis()
		operations[key] = snapshot(runtime.state)
		runtimes.remove(key)
		// Give an offline pilot the usual reconnect window after a long load completes.
		if (runtime.importSession == null && runtime.ship.playerPilot == null) runtime.ship.lastUnpilotTime = System.nanoTime()
		releaseLoadChunks(key)
		if (runtime.state.processed > 0) runtime.ship.calculateHitbox()
		persistAndSettle(runtime.state, runtime.importSession, stopped = false)
		updateDisplays(key, clearHud = true)
		if (runtime.placedCrates > 0) {
			log.info("Freight load ${runtime.state.operationId} on ship $key placed ${runtime.placedCrates} crates. " +
				"Peak ${runtime.peakPlacementsInSecond} placements in a rolling second.")
		}
	}

	private fun failOperation(key: Oid<*>, reviewLoading: Boolean) {
		val state = operationStates[key] ?: return
		val needsReview = reviewLoading && state.operationType == OperationType.LOADING.name
		state.status = if (needsReview) OperationStatus.REVIEW_REQUIRED.name else OperationStatus.FAILED.name
		state.updatedAtMillis = System.currentTimeMillis()
		if (needsReview) log.warn("Paid freight operation ${state.operationId} for ship $key needs reconciliation (${state.processed}/${state.total}).")
		else state.queuedItems = emptyList()
		operations[key] = snapshot(state)
		val runtime = runtimes.remove(key)
		releaseLoadChunks(key)
		persistAndSettle(state, runtime?.importSession, stopped = true)
		if (runtime != null && state.processed > 0) runtime.ship.calculateHitbox()
		updateDisplays(key, clearHud = true)
	}

	private fun persistAndSettle(
		state: CargoOperationData,
		session: ShipmentManager.JumpFreighterImportSession?,
		stopped: Boolean
	) {
		if (session == null) {
			persist(state)
			return
		}
		session.halt()
		state.unsettledDeliveries = session.unsettledDeliveries()
		persist(state) { saved ->
			if (state.unsettledDeliveries.isEmpty()) return@persist
			if (!saved || !session.settle(stopped)) {
				state.status = OperationStatus.REVIEW_REQUIRED.name
				operations[state.shipId] = snapshot(state)
				log.error("Freight operation ${state.operationId} needs payout review: ${state.unsettledDeliveries}")
				persist(state)
				updateDisplays(state.shipId, clearHud = true)
				return@persist
			}
			state.unsettledDeliveries = emptyMap()
			persist(state)
		}
	}

	private fun snapshot(state: CargoOperationData) = CargoOperationSnapshot(
		OperationType.valueOf(state.operationType), OperationStatus.valueOf(state.status), state.processed, state.total,
		runtimes[state.shipId]?.takeIf { state.status in ACTIVE_STATUS_NAMES }?.timing?.remainingMillis(state.total - state.processed)
	)

	private fun persist(state: CargoOperationData, onSaved: ((Boolean) -> Unit)? = null) {
		val copy = state.copy(slotKeys = state.slotKeys.toList(), queuedItems = state.queuedItems.toList())
		runCatching {
			dbWriter.execute {
				val saved = runCatching { CargoOperationData.save(copy) }
					.onFailure { log.error("Failed to persist cargo operation ${copy._id}", it) }
					.isSuccess
				onSaved?.let { callback -> Tasks.sync { callback(saved) } }
			}
		}.onFailure {
			log.error("Unable to queue cargo operation persistence for ${copy._id}", it)
			onSaved?.let { callback -> callback(false) }
		}
	}

	private fun operationNeedsReconciliation(key: Oid<*>): Boolean =
		operationStates[key]?.let {
			it.pendingForfeiture || it.unsettledDeliveries.isNotEmpty() ||
				it.status == OperationStatus.REVIEW_REQUIRED.name || it.status == OperationStatus.INTERRUPTED.name
		} == true

	private fun reconcileStoppedLoading(key: Oid<*>, state: CargoOperationData) {
		if (!reconcilingStops.add(key)) return
		val checkpoint = state.copy()
		val amount = (state.total - state.processed).coerceAtLeast(0)
		runCatching {
			dbWriter.execute {
				val saved = runCatching {
					CargoOperationData.save(checkpoint)
					if (amount > 0) {
						check(CargoCrateShipment.forfeitOnce(checkNotNull(checkpoint.shipmentId), amount, checkpoint.operationId))
					}
					checkpoint.pendingForfeiture = false
					CargoOperationData.save(checkpoint)
				}.onFailure { log.error("Unable to reconcile stopped freight operation ${checkpoint.operationId}", it) }.isSuccess
				Tasks.sync {
					reconcilingStops.remove(key)
					if (saved && operationStates[key] === state) state.pendingForfeiture = false
				}
			}
		}.onFailure {
			reconcilingStops.remove(key)
			log.error("Unable to queue stopped freight operation ${checkpoint.operationId}", it)
		}
	}

	private fun updateDisplays(key: Oid<*>, clearHud: Boolean = false) {
		val state = operations[key]
		integrations[key]?.sign()?.let { sign ->
			val line = when (state?.status) {
				OperationStatus.LOADING, OperationStatus.UNLOADING -> "${ProgressMultiblock.formatProgressString(state.percent / 100.0)}%"
				OperationStatus.STOPPED -> "Stopped"
				OperationStatus.COMPLETED -> "Complete"
				OperationStatus.FAILED -> "Failed"
				OperationStatus.REVIEW_REQUIRED -> "Needs review"
				OperationStatus.INTERRUPTED -> "Interrupted"
				else -> "Idle"
			}
			val side = sign.getSide(Side.FRONT)
			val component = text(line)
			if (side.line(3) != component) {
				side.line(3, component)
				sign.update(false, false)
			}
		}
		panels[key]?.forEach { it.setItem(4, statusButton(key)) }

		val pilot = runtimes[key]?.ship?.playerPilot
		val previous = hudPilots[key]
		if (clearHud || state == null || state.status !in ACTIVE_STATUSES || pilot == null) {
			hudPilots.remove(key)?.sendActionBar(empty())
			return
		}
		if (previous != null && previous != pilot) previous.sendActionBar(empty())
		hudPilots[key] = pilot
		val bar = "[" + "█".repeat(state.percent / 10) + "░".repeat(10 - state.percent / 10) + "]"
		val remain = state.remainingMillis?.let(::formatTime) ?: "--:--"
		val label = if (state.type == OperationType.LOADING) "Export" else "Import"
		pilot.sendActionBar(text("$label $bar ${state.percent}% · ${state.processed}/${state.total} · $remain", NamedTextColor.AQUA))
	}

	private fun stop(ship: ActiveControlledStarship, player: Player): Boolean {
		if (!validateAccess(player, ship)) return false
		val key = ship.dataId
		if (pendingOperations.remove(key) != null) {
			player.sendMessage(text("Cargo import preparation stopped."))
			return true
		}
		val state = operationStates[key]
		if (state == null) {
			player.userError("This ship has no cargo operation to stop.")
			return false
		}
		val status = OperationStatus.valueOf(state.status)
		val type = OperationType.valueOf(state.operationType)
		if (!canStopCargo(status, type, verifiedLoad = true)) {
			player.userError(if (status == OperationStatus.REVIEW_REQUIRED) {
				"Staff must review the payout for operation ${state.operationId}."
			} else {
				"This ship has no cargo operation to stop."
			})
			return false
		}
		if (!canStopCargo(status, type, verifiedLoad = false) || (type == OperationType.LOADING && runtimes[key] == null)) {
			val integration = integrations[key]
			val actual = if (state.operationType == OperationType.LOADING.name && integration != null) {
				verifiedLoadProgress(ship, integration, state, state.slotKeys.mapNotNull(::decodeSlot))
					?: verifiedAboardLoad(ship, state)?.processed
			} else null
			if (actual == null) {
				player.userError("The saved cargo count could not be verified. Staff must review operation ${state.operationId}.")
				return false
			}
			state.processed = actual
		}

		val remaining = (state.total - state.processed).coerceAtLeast(0)
		state.status = OperationStatus.STOPPED.name
		state.updatedAtMillis = System.currentTimeMillis()
		state.queuedItems = emptyList()
		operations[key] = snapshot(state)
		val runtime = runtimes.remove(key)
		releaseLoadChunks(key)
		if (runtime != null && state.processed > 0) runtime.ship.calculateHitbox()
		state.pendingForfeiture = state.operationType == OperationType.LOADING.name && remaining > 0
		if (state.pendingForfeiture) reconcileStoppedLoading(key, state)
		else persistAndSettle(state, runtime?.importSession, stopped = true)
		updateDisplays(key, clearHud = true)
		val detail = if (state.operationType == OperationType.LOADING.name) {
			"Kept ${state.processed} loaded crates and forfeited $remaining unloaded crates."
		} else "Unprocessed crates remain aboard."
		player.sendMessage(text("Cargo operation stopped. $detail"))
		return true
	}

	/** Staff can retry a paid loading checkpoint after independently verifying the original debit. */
	internal fun recoverReviewedLoad(player: Player, operationId: String) {
		if (!player.hasPermission("starlegacy.starshipdebug")) return
		val ship = ActiveStarships.findByPilot(player)
		if (ship == null) {
			player.userError("Pilot the affected ship and open its Cargo Placer first.")
			return
		}
		if (!validateAccess(player, ship)) return
		val state = operationStates[ship.dataId]
		val integration = integrations[ship.dataId]
		if (!initialized || integration?.isIntact() != true) {
			player.userError("Open the affected ship's intact Cargo Placer before recovering the load.")
			return
		}
		if (state == null) {
			reattachOrphanedLoad(player, ship, integration, operationId)
			return
		}
		if (!isReviewedLoad(state, operationId)) {
			player.userError("No matching interrupted paid load on this ship.")
			return
		}
		if (checkingRecoveries.putIfAbsent(ship.dataId, ship) != null) {
			player.userError("A recovery check is already running for this ship.")
			return
		}
		Tasks.async {
			val valid = validRecoveryShipment(state)
			Tasks.sync {
				if (!checkingRecoveries.remove(ship.dataId, ship)) return@sync
				if (!player.isOnline || ActiveStarships.findByPilot(player) !== ship || operationStates[ship.dataId] !== state) return@sync
				if (!player.hasPermission("starlegacy.starshipdebug") || !validateAccess(player, ship)) return@sync
				if (!isReviewedLoad(state, operationId)) return@sync
				if (!valid) {
					player.userError("Recovery refused for $operationId. Verify the unexpired shipment, original slot positions, and crate tags.")
					return@sync
				}
				resumeReviewedLoad(player, ship, integration, state, allowTranslation = true)
			}
		}
	}

	private fun reattachOrphanedLoad(player: Player, ship: ActiveControlledStarship, integration: CargoIntegration, operationId: String) {
		@Suppress("UNCHECKED_CAST")
		val key = ship.dataId as Oid<StarshipData>
		val data = ship.data as? PlayerStarshipData
		val state = operationStates.values.singleOrNull { it.operationId == operationId }
		if (state == null || data == null || isOperationActive(ship) || ActiveStarships[state.shipId] != null ||
			state.shipId in reattachingLoads || !matchesOrphanedLoadSite(state, data.captain, ship.world.uid.toString(), data.blockKey)
		) {
			player.userError("No recoverable load matches this ship's captain, world, and original computer location.")
			return
		}
		val rebound = state.copy(shipId = key, status = OperationStatus.INTERRUPTED.name, updatedAtMillis = System.currentTimeMillis())
		val slots = state.slotKeys.mapNotNull(::decodeSlot)
		val verified = verifiedLoadProgress(ship, integration, rebound, slots)
		if (verified == null || verified == 0 || emptyValidSlots(ship, slots.drop(verified)).size != slots.size - verified) {
			player.userError("The saved crate tags or remaining slots do not match this hold. Staff review is required.")
			return
		}

		reattachingLoads.add(state.shipId)
		reattachingLoads.add(key)
		try {
			dbWriter.execute {
				@Suppress("UNCHECKED_CAST")
				val originalId = state.shipId as Oid<PlayerStarshipData>
				fun confirmedCheckpoint(): CargoOperationData? {
					val persisted = CargoOperationData.getForShip(key)
					if (persisted == null) return null
					check(persisted.operationId == operationId && persisted.status == rebound.status &&
						persisted.updatedAtMillis == rebound.updatedAtMillis
					) { "Ship $key already has a saved freight operation" }
					return persisted
				}
				val result = runCatching {
					if (PlayerStarshipData.findById(originalId) != null || !validRecoveryShipment(state)) return@runCatching null
					if (CargoOperationData.reattach(state, rebound)) rebound else confirmedCheckpoint()
				}.recoverCatching { error ->
					log.error("Could not confirm freight reattachment for $operationId", error)
					confirmedCheckpoint()
				}
				if (!IonServer.isEnabled) return@execute
				Tasks.sync {
					reattachingLoads.remove(state.shipId)
					if (result.isFailure) {
						log.error("Freight reattachment outcome is unknown for $operationId on $key", result.exceptionOrNull())
						if (player.isOnline) player.userError("Restart the server to verify the saved freight checkpoint for $operationId.")
						return@sync
					}
					reattachingLoads.remove(key)
					val saved = result.getOrNull()
					if (saved == null) {
						if (player.isOnline) player.userError("Recovery refused. Verify the original registration and paid shipment.")
						return@sync
					}
					operationStates.remove(state.shipId, state)
					operations.remove(state.shipId)
					operationStates[key] = saved
					operations[key] = snapshot(saved)
					log.info("Reattached freight operation $operationId from ship ${state.shipId} to $key")
					if (player.isOnline && ActiveStarships.findByPilot(player) === ship &&
						player.hasPermission("starlegacy.starshipdebug") && validateAccess(player, ship)
					) resumeReviewedLoad(player, ship, integration, saved, allowTranslation = false)
				}
			}
		} catch (exception: java.util.concurrent.RejectedExecutionException) {
			reattachingLoads.remove(state.shipId)
			reattachingLoads.remove(key)
			log.error("Could not queue freight recovery for $operationId", exception)
			player.userError("Freight recovery is temporarily unavailable.")
		}
	}

	private fun resumeReviewedLoad(player: Player, ship: ActiveControlledStarship, integration: CargoIntegration, state: CargoOperationData, allowTranslation: Boolean) {
		val operationId = state.operationId
		val accepted = recoverLoading(ship, integration, state, allowTranslation) { saved ->
			if (saved) {
				log.info("${player.name} recovered paid freight operation $operationId from ${state.processed}/${state.total}")
				if (player.isOnline) player.sendMessage(text("Recovered paid load $operationId using the original payment."))
			} else if (player.isOnline) {
				player.userError("The recovery checkpoint could not be saved. Freight operation $operationId still needs review.")
			}
		}
		if (!accepted) player.userError("Recovery refused for $operationId. Check the saved cargo positions and crate tags.")
	}

	@EventHandler(priority = EventPriority.LOWEST)
	fun onPilotQuit(event: PlayerQuitEvent) {
		val ship = ActiveStarships.findByPilot(event.player) ?: return
		pendingOperations.remove(ship.dataId)
		hudPilots.remove(ship.dataId)
		val type = runtimes[ship.dataId]?.state?.operationType?.let(OperationType::valueOf)
		if (haltCargoOnDisconnect(type)) {
			failOperation(ship.dataId, reviewLoading = false)
		}
	}

	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
	fun onTranslate(event: StarshipTranslateEvent) {
		if (isOperationActive(event.starship)) event.isCancelled = true
	}

	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
	fun onRotate(event: StarshipRotateEvent) {
		if (isOperationActive(event.starship)) event.isCancelled = true
	}

	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
	fun onRelease(event: StarshipReleaseEvent) {
		if (isOperationActive(event.starship)) event.isCancelled = true
	}

	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
	fun onUnpilot(event: StarshipUnpilotEvent) {
		if (event.cancellable && isOperationActive(event.starship)) event.isCancelled = true
	}

	internal fun keepsShipActive(ship: ActiveStarship): Boolean =
		runtimes[ship.dataId]?.let { it.ship === ship && it.state.status == OperationStatus.LOADING.name } == true

	private fun isOperationActive(ship: ActiveStarship): Boolean {
		val key = ship.dataId
		return key in pendingOperations || key in reattachingLoads || operations[key]?.status in ACTIVE_STATUSES
	}

	private fun formatTime(millis: Long): String {
		val seconds = (millis + 999L) / 1000L
		return "%02d:%02d".format(seconds / 60, seconds % 60)
	}

	private fun net.kyori.adventure.text.Component.toItemStack(material: Material): ItemStack =
		ItemStack(material).also { it.editMeta { meta -> meta.displayName(this) } }

	private fun newDbWriter() = Executors.newSingleThreadExecutor(Tasks.namedThreadFactory("jump-freighter-cargo-db"))
}
