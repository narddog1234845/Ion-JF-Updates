package net.horizonsend.ion.server.features.economy.cargotrade

import net.horizonsend.ion.common.database.Oid
import net.horizonsend.ion.common.database.schema.economy.CityNPC
import net.horizonsend.ion.common.database.schema.economy.CargoCrateShipment
import net.horizonsend.ion.common.database.schema.economy.JumpFreighterCargoOperation as CargoOperationData
import net.horizonsend.ion.common.database.schema.starships.PlayerStarshipData
import net.horizonsend.ion.common.database.schema.starships.StarshipData
import net.horizonsend.ion.common.extensions.userError
import net.horizonsend.ion.server.core.IonServerComponent
import net.horizonsend.ion.server.features.economy.city.CityNPCs
import net.horizonsend.ion.server.features.economy.city.TradeCities
import net.horizonsend.ion.server.features.economy.city.TradeCityData
import net.horizonsend.ion.server.features.cache.trade.CargoCrates
import net.horizonsend.ion.server.features.economy.cargotrade.ShipmentManager.getShipmentItemId
import net.horizonsend.ion.server.features.gui.GuiText
import net.horizonsend.ion.server.features.starship.EVENT_SHIP_PERMISSION
import net.horizonsend.ion.server.features.starship.hasFreightCapacity
import net.horizonsend.ion.server.features.starship.active.ActiveStarship
import net.horizonsend.ion.server.features.starship.active.ActiveStarships
import net.horizonsend.ion.server.features.starship.active.ActiveControlledStarship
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
import net.horizonsend.ion.server.miscellaneous.utils.slPlayerId
import net.kyori.adventure.text.Component.text
import net.kyori.adventure.text.Component.empty
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Material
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
	private const val NPC_RANGE_SQUARED = 200.0 * 200.0
	private const val DISPLAY_INTERVAL_NANOS = 1_000_000_000L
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

	enum class OperationType { LOADING, UNLOADING }
	enum class OperationStatus { IDLE, LOADING, UNLOADING, STOPPED, COMPLETED, FAILED, REVIEW_REQUIRED }

	data class CargoSlot(val piston: Vec3i, val crate: Vec3i, val pistonFacing: BlockFace)
	data class CargoOperationSnapshot(
		val type: OperationType,
		val status: OperationStatus,
		val processed: Int,
		val total: Int,
		val startedAtMillis: Long
	) {
		val percent: Int get() = if (total <= 0) 0 else (processed * 100 / total).coerceIn(0, 100)
		val remainingMillis: Long
			get() {
				if (processed <= 0 || total <= processed) return 0L
				val elapsed = (System.currentTimeMillis() - startedAtMillis).coerceAtLeast(1L)
				return ((elapsed.toDouble() / processed) * (total - processed)).toLong()
			}
	}
	private data class RuntimeOperation(
		val ship: ActiveControlledStarship,
		val integration: CargoIntegration,
		val state: CargoOperationData,
		val items: List<ItemStack>,
		val slots: List<CargoSlot>,
		val importSession: ShipmentManager.JumpFreighterImportSession? = null,
		var nextLoadAtNanos: Long = 0L,
		var ready: Boolean = true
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
				operations[key] = CargoOperationSnapshot(type, status, saved.processed, saved.total, saved.startedAtMillis)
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
		pendingOperations.clear()
		dbWriter.shutdown()
		try {
			dbWriter.awaitTermination(5, TimeUnit.SECONDS)
		} catch (exception: InterruptedException) {
			Thread.currentThread().interrupt()
		}
	}

	private data class CargoIntegration(val sign: () -> Sign?)

	/** Bind the activated terminal to the current ship instance. */

	fun unregister(ship: ActiveStarship) {
		(ship as? ActiveControlledStarship)?.dataId?.let {
			integrations.remove(it as Oid<*>)
			panels.remove(it as Oid<*>)
		}
	}

	private fun openControlUi(player: Player, ship: ActiveControlledStarship) {
		val integration = integrations[ship.dataId as Oid<*>]
		if (integration == null || integration.sign() == null) {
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
		return CargoIntegration(
			sign = {
				if (ship.world != world) null
				else (getBlockIfLoaded(world, position.x, position.y, position.z)?.state as? Sign)
					?.takeIf { CargoPlacerMultiblock.isOnShip(it, ship) }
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
		val runtime = runtimes[key]
		if (runtime != null) failOperation(key, reviewLoading = true)
		unregister(ship)
	}

	private fun recoverCargoPlacer(ship: ActiveControlledStarship) {
		if (!hasFreightCapacity(ship.type.name, canTestEventShips = true) || runtimes.containsKey(ship.dataId)) return
		if (operationStates[ship.dataId]?.status != OperationStatus.LOADING.name) return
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
			failOperation(ship.dataId, reviewLoading = true)
			return
		}
		val integration = integrationFor(ship, sign)
		integrations[ship.dataId] = integration
		val state = operationStates[ship.dataId] ?: return
		recoverLoading(ship, integration, state)
	}

	fun operationState(ship: ActiveControlledStarship): CargoOperationSnapshot? = operations[ship.dataId as Oid<*>]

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
		if (!initialized || operationNeedsReconciliation(key) || count <= 0 || ship.hasPendingMovement || ship.isTeleporting || !validateAccess(player, ship) || key in pendingOperations || operations[key]?.status in ACTIVE_STATUSES || operationStates[key]?.status in ACTIVE_STATUS_NAMES) return false
		if (integrations[key]?.sign() == null) return false
		return availableSlots(ship, count).size == count
	}

	fun validateExportContext(player: Player, ship: ActiveControlledStarship, city: TradeCityData): Boolean {
		if (!validateAccess(player, ship) || ActiveStarships[ship.dataId] !== ship) return false
		return nearbyCity(player, CityNPC.Type.EXPORTER)?.territoryId == city.territoryId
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
			shipmentId = shipmentId
		)
		val snapshot = snapshot(state)
		val existing = operationStates[key]
		if (operations[key]?.status in ACTIVE_STATUSES) return false
		if (existing != null && existing.status in ACTIVE_STATUS_NAMES) return false
		operationStates[key] = state
		operations[key] = snapshot
		val runtime = RuntimeOperation(ship, integration, state, items, slots, nextLoadAtNanos = nextCargoLoadAt(System.nanoTime()), ready = false)
		runtimes[key] = runtime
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

	private fun recoverLoading(ship: ActiveControlledStarship, integration: CargoIntegration, state: CargoOperationData) {
		val key = ship.dataId
		if (runtimes.containsKey(key)) return
		val items = runCatching {
			state.queuedItems.map { ItemStack.deserializeBytes(Base64.getDecoder().decode(it)) }
		}.getOrNull()
		val slots = state.slotKeys.mapNotNull(::decodeSlot)
		if (items == null || (items.size != 1 && items.size != state.total) || slots.size != state.total || slots.any { !ship.contains(it.piston.x, it.piston.y, it.piston.z) }) {
			failOperation(key, reviewLoading = true)
			return
		}
		if (state.processed !in 0..state.total || slots.take(state.processed).any { slot ->
			readCrate(ship, slot)?.let(::getShipmentItemId) != state.shipmentId
		}) {
			failOperation(key, reviewLoading = true)
			return
		}
		slots.take(state.processed).forEach { slot ->
			ship.blocks.add(blockKey(slot.crate.x, slot.crate.y, slot.crate.z))
		}
		if (state.processed > 0) ship.calculateHitbox()
		runtimes[key] = RuntimeOperation(ship, integration, state, items, slots, nextLoadAtNanos = nextCargoLoadAt(System.nanoTime()), ready = true)
		updateDisplays(key)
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
			val importer = findNearbyNpc(viewer, CityNPC.Type.IMPORTER)
			if (importer == null) {
				viewer.userError("No unambiguous importer is within 200 blocks.")
				return@makeGuiButton
			}
			if (!startUnloading(viewer, ship, integration, importer)) viewer.userError("No eligible cargo can be imported at ${importer.displayName}.")
		})
		gui.setItem(13, text("EXPORT", NamedTextColor.GOLD).toItemStack(Material.CHEST).makeGuiButton { _, viewer ->
			if (!revalidate(viewer, ship)) return@makeGuiButton
			val exporter = findNearbyNpc(viewer, CityNPC.Type.EXPORTER)
			if (exporter == null) {
				viewer.userError("No exporter is within 200 blocks.")
				return@makeGuiButton
			}
			if (!validateExportContext(viewer, ship, exporter)) {
				viewer.userError("The exporter could not be validated for this ship.")
				return@makeGuiButton
			}
			ShipmentManager.openJumpFreighterShipmentSelectMenu(viewer, exporter, ship)
		})
		gui.setItem(15, text("STOP", NamedTextColor.RED).toItemStack(Material.BARRIER).makeGuiButton { _, viewer ->
			if (!revalidate(viewer, ship)) return@makeGuiButton
			stop(ship, viewer)
			viewer.closeInventory()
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
		val remain = if (operation == null || processed == 0) "--:--" else formatTime(operation.remainingMillis)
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
		if (ship == null || ship !== original || !validateAccess(player, ship) || integrations[ship.dataId]?.sign() == null) {
			player.closeInventory()
			return false
		}
		return true
	}

	private fun findNearbyNpc(player: Player, type: CityNPC.Type): TradeCityData? {
		return CityNPCs.manager.allNPCs().asSequence()
			.filter { CityNPCs.getCityNpcType(it) == type }
			.filter { it.isSpawned && it.entity.world.uid == player.world.uid }
			.filter { it.entity.location.distanceSquared(player.location) <= NPC_RANGE_SQUARED }
			.mapNotNull { npc ->
				val territory = net.horizonsend.ion.server.features.nations.region.Regions
					.findFirstOf<net.horizonsend.ion.server.features.nations.region.types.RegionTerritory>(npc.storedLocation)
				territory?.let(TradeCities::getIfCity)
			}
			.distinctBy { it.territoryId }
			.singleOrNull()
	}

	private fun nearbyCity(player: Player, type: CityNPC.Type): TradeCityData? = findNearbyNpc(player, type)

	private fun importerAvailable(city: TradeCityData, player: Player): Boolean = CityNPCs.manager.allNPCs().any { npc ->
		if (!player.isOnline || CityNPCs.getCityNpcType(npc) != CityNPC.Type.IMPORTER || !npc.isSpawned || npc.entity.world != player.world) return@any false
		if (npc.entity.location.distanceSquared(player.location) > NPC_RANGE_SQUARED) return@any false
		val territory = net.horizonsend.ion.server.features.nations.region.Regions
			.findFirstOf<net.horizonsend.ion.server.features.nations.region.types.RegionTerritory>(npc.storedLocation)
		territory?.id == city.territoryId
	}

	private fun startUnloading(player: Player, ship: ActiveControlledStarship, integration: CargoIntegration, importer: TradeCityData): Boolean {
		val key = ship.dataId
		if (!initialized || operationNeedsReconciliation(key) || ship.hasPendingMovement || ship.isTeleporting || operations[key]?.status in ACTIVE_STATUSES || operationStates[key]?.status in ACTIVE_STATUS_NAMES || key in pendingOperations) return false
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
			return false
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
				canUseFreightShipType(player, ship.type.name) && integration.sign() != null && importerAvailable(importer, player)
		}) { session, error ->
			if (pendingOperations[key] != request) return@prepareJumpFreighterImport
			if (session == null || session.total == 0) {
				pendingOperations.remove(key, request)
				if (player.isOnline) player.userError(error ?: "No crates for ${importer.displayName} passed shipment validation.")
				return@prepareJumpFreighterImport
			}
			if (!player.isOnline || !revalidate(player, ship) || nearbyCity(player, CityNPC.Type.IMPORTER)?.territoryId != importer.territoryId) {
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
		return true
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
			runtimes.keys.forEach { key ->
				runCatching { updateDisplays(key) }.onFailure { log.warn("Unable to refresh freight displays for $key", it) }
			}
		}
		operationLoop@ for ((key, runtime) in runtimes) try {
			if (!runtime.ready) continue
			if (ActiveStarships[runtime.ship.dataId] !== runtime.ship || runtime.ship.isExploding || runtime.integration.sign() == null) {
				failOperation(key, reviewLoading = true)
				continue@operationLoop
			}
			if (runtime.state.status == OperationStatus.UNLOADING.name) {
				val session = runtime.importSession
				if (session == null) {
					failOperation(key, false)
					continue@operationLoop
				}
				if (session.processed >= session.total) {
					completeOperation(key, runtime)
					continue@operationLoop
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
				continue@operationLoop
			}
			if (runtime.state.status != OperationStatus.LOADING.name || System.nanoTime() < runtime.nextLoadAtNanos) continue@operationLoop
			if (runtime.state.processed >= runtime.state.total) {
				completeOperation(key, runtime)
				continue@operationLoop
			}
			val index = runtime.state.processed
			val slot = runtime.slots[index]
			val existing = readCrate(runtime.ship, slot)
			val alreadyPlaced = existing != null && getShipmentItemId(existing) == runtime.state.shipmentId
			val item = (runtime.items.singleOrNull() ?: runtime.items[index]).clone().also {
				it.editPersistentDataContainer { data ->
					data.set(NamespacedKeys.CARGO_DELIVERY_TOKEN, PersistentDataType.STRING, "${runtime.state.operationId}:$index")
				}
			}
			if (!alreadyPlaced && (existing != null || !placeCrate(runtime.ship, slot, item))) {
				log.warn("Jump Freighter cargo slot became invalid for ship ${runtime.ship.dataId}; stopping loading safely")
				failOperation(key, reviewLoading = true)
				continue@operationLoop
			}
			if (alreadyPlaced) runtime.ship.blocks.add(blockKey(slot.crate.x, slot.crate.y, slot.crate.z))
			runtime.state.processed++
			runtime.state.updatedAtMillis = System.currentTimeMillis()
			runtime.nextLoadAtNanos = nextCargoLoadAt(System.nanoTime())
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
			failOperation(key, reviewLoading = true)
		}
	}

	private fun completeOperation(key: Oid<*>, runtime: RuntimeOperation) {
		runtime.state.status = OperationStatus.COMPLETED.name
		runtime.state.queuedItems = emptyList()
		runtime.state.updatedAtMillis = System.currentTimeMillis()
		operations[key] = snapshot(runtime.state)
		runtimes.remove(key)
		if (runtime.state.processed > 0) runtime.ship.calculateHitbox()
		persistAndSettle(runtime.state, runtime.importSession, stopped = false)
		updateDisplays(key, clearHud = true)
	}

	private fun failOperation(key: Oid<*>, reviewLoading: Boolean) {
		val state = operationStates[key] ?: return
		val needsReview = reviewLoading && state.operationType == OperationType.LOADING.name
		state.status = if (needsReview) OperationStatus.REVIEW_REQUIRED.name else OperationStatus.FAILED.name
		state.updatedAtMillis = System.currentTimeMillis()
		if (needsReview) log.warn("Paid freight operation ${state._id} for ship $key needs reconciliation (${state.processed}/${state.total}).")
		else state.queuedItems = emptyList()
		operations[key] = snapshot(state)
		val runtime = runtimes.remove(key)
		if (runtime != null && state.processed > 0) runtime.ship.calculateHitbox()
		persistAndSettle(state, runtime?.importSession, stopped = true)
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
		OperationType.valueOf(state.operationType), OperationStatus.valueOf(state.status), state.processed, state.total, state.startedAtMillis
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
			it.pendingForfeiture || it.unsettledDeliveries.isNotEmpty() || it.status == OperationStatus.REVIEW_REQUIRED.name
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
		val remain = if (state.processed == 0) "--:--" else formatTime(state.remainingMillis)
		val label = if (state.type == OperationType.LOADING) "Export" else "Import"
		pilot.sendActionBar(text("$label $bar ${state.percent}% · ${state.processed}/${state.total} · $remain", NamedTextColor.AQUA))
	}

	private fun stop(ship: ActiveControlledStarship, player: Player) {
		if (!validateAccess(player, ship)) return
		val key = ship.dataId
		if (pendingOperations.remove(key) != null) return
		val current = operations[key] ?: return
		if (current.status !in ACTIVE_STATUSES) return
		val state = operationStates[key] ?: return
		val remaining = (state.total - state.processed).coerceAtLeast(0)
		state.status = OperationStatus.STOPPED.name
		state.updatedAtMillis = System.currentTimeMillis()
		state.queuedItems = emptyList()
		operations[key] = snapshot(state)
		val runtime = runtimes.remove(key)
		if (runtime != null && state.processed > 0) runtime.ship.calculateHitbox()
		state.pendingForfeiture = state.operationType == OperationType.LOADING.name && remaining > 0
		if (state.pendingForfeiture) reconcileStoppedLoading(key, state)
		else persistAndSettle(state, runtime?.importSession, stopped = true)
		updateDisplays(key, clearHud = true)
	}

	@EventHandler(priority = EventPriority.LOWEST)
	fun onPilotQuit(event: PlayerQuitEvent) {
		val ship = ActiveStarships.findByPilot(event.player) ?: return
		pendingOperations.remove(ship.dataId)
		if (runtimes.containsKey(ship.dataId)) failOperation(ship.dataId, reviewLoading = true)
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
		if (isOperationActive(event.starship)) event.isCancelled = true
	}

	private fun isOperationActive(ship: ActiveStarship): Boolean {
		val key = ship.dataId
		return key in pendingOperations || operations[key]?.status in ACTIVE_STATUSES
	}

	private fun formatTime(millis: Long): String {
		val seconds = millis / 1000L
		return "%02d:%02d".format(seconds / 60, seconds % 60)
	}

	private fun net.kyori.adventure.text.Component.toItemStack(material: Material): ItemStack =
		ItemStack(material).also { it.editMeta { meta -> meta.displayName(this) } }

	private fun newDbWriter() = Executors.newSingleThreadExecutor(Tasks.namedThreadFactory("jump-freighter-cargo-db"))
}
