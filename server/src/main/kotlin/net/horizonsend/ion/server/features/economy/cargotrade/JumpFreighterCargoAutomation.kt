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
import net.horizonsend.ion.server.features.starship.StarshipType
import net.horizonsend.ion.server.features.starship.remainingJumpFreighterCapacity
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
import net.horizonsend.ion.server.miscellaneous.utils.Tasks
import net.horizonsend.ion.server.miscellaneous.utils.isPilot
import net.horizonsend.ion.server.miscellaneous.utils.msg
import net.horizonsend.ion.server.miscellaneous.utils.coordinates.Vec3i
import net.horizonsend.ion.server.miscellaneous.utils.coordinates.blockKey
import net.horizonsend.ion.server.miscellaneous.utils.getBlockIfLoaded
import net.horizonsend.ion.server.miscellaneous.utils.getBlockTypeSafe
import net.horizonsend.ion.server.miscellaneous.utils.isShulkerBox
import net.horizonsend.ion.server.miscellaneous.utils.slPlayerId
import net.kyori.adventure.text.Component.text
import net.kyori.adventure.text.Component.empty
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.block.Sign
import org.bukkit.block.data.Directional
import org.bukkit.block.sign.Side
import org.bukkit.block.ShulkerBox
import org.bukkit.block.data.type.Piston
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.scheduler.BukkitTask
import xyz.xenondevs.invui.gui.Gui
import xyz.xenondevs.invui.window.Window
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.Base64

/**
 * Runs shipment operations for the Cargo Placer terminal and the ship's own cargo slots.
 */
object JumpFreighterCargoAutomation : IonServerComponent() {
	private const val NPC_RANGE_SQUARED = 200.0 * 200.0
	private const val NANOS_PER_CRATE = (1_000_000_000L + 5L) / 6L
	private val SUPPORTED_SHIP_TYPES = setOf(StarshipType.JUMP_FREIGHTER)
	private val ACTIVE_STATUSES = setOf(OperationStatus.LOADING, OperationStatus.UNLOADING)
	private val ACTIVE_STATUS_NAMES = ACTIVE_STATUSES.mapTo(mutableSetOf()) { it.name }
	private val integrations = ConcurrentHashMap<Oid<*>, CargoIntegration>()
	private val operationStates = ConcurrentHashMap<Oid<*>, CargoOperationData>()
	private val operations = ConcurrentHashMap<Oid<*>, CargoOperationSnapshot>()
	private val runtimes = ConcurrentHashMap<Oid<*>, RuntimeOperation>()
	private val pendingOperations = ConcurrentHashMap.newKeySet<Oid<*>>()
	private val panels = ConcurrentHashMap<Oid<*>, MutableSet<Gui>>()
	private var dbWriter = newDbWriter()
	private var ticker: BukkitTask? = null

	enum class OperationType { LOADING, UNLOADING }
	enum class OperationStatus { IDLE, LOADING, UNLOADING, STOPPED, COMPLETED, FAILED }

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
			CargoOperationData.all().forEach { saved ->
				val key = saved.shipId as Oid<*>
				if (saved.status == OperationStatus.UNLOADING.name) {
					// Imported crates are never replayed after a restart; any unprocessed crates remain in their slots.
					saved.status = OperationStatus.FAILED.name
					saved.updatedAtMillis = System.currentTimeMillis()
					saved.queuedItems = emptyList()
					persist(saved)
				}
				operationStates[key] = saved
				val type = runCatching { OperationType.valueOf(saved.operationType) }.getOrNull() ?: return@forEach
				val status = runCatching { OperationStatus.valueOf(saved.status) }.getOrNull() ?: OperationStatus.FAILED
				operations[key] = CargoOperationSnapshot(type, status, saved.processed, saved.total, saved.startedAtMillis)
			}
			Tasks.sync {
				ActiveStarships.allControlledStarships().forEach(::recoverCargoPlacer)
				ticker = Tasks.syncRepeat(1L, 1L, ::tickOperations)
			}
		}
	}

	override fun onDisable() {
		ticker?.cancel()
		ticker = null
		// Persisted active work is recovered when its Jump Freighter multiblock registers again.
		runtimes.values.forEach { it.importSession?.finish(stopped = true) }
		runtimes.clear()
		pendingOperations.clear()
		dbWriter.shutdown()
		try {
			dbWriter.awaitTermination(5, TimeUnit.SECONDS)
		} catch (exception: InterruptedException) {
			Thread.currentThread().interrupt()
		}
	}

	data class CargoIntegration(
		val sign: () -> Sign?,
		val slots: () -> List<CargoSlot>,
		val updatePercent: (Int?, OperationStatus) -> Unit = { _, _ -> }
	)

	/** Bind the activated terminal to the current ship instance. */
	fun register(ship: ActiveControlledStarship, integration: CargoIntegration) {
		check(ship.type in SUPPORTED_SHIP_TYPES) { "Cargo automation does not support ${ship.type.displayName}" }
		val key = ship.dataId as Oid<*>
		integrations[key] = integration
		val saved = operationStates[key]
		if (saved != null && saved.status == OperationStatus.LOADING.name) {
			recoverLoading(ship, integration, saved)
		}
	}

	fun unregister(ship: ActiveStarship) {
		(ship as? ActiveControlledStarship)?.dataId?.let {
			integrations.remove(it as Oid<*>)
			panels.remove(it as Oid<*>)
		}
	}

	fun openControlUi(player: Player, ship: ActiveControlledStarship) {
		if (!validateAccess(player, ship)) return
		val integration = integrations[ship.dataId as Oid<*>]
		if (integration == null || integration.sign() == null) {
			player.userError("Jump Freighter cargo controls are unavailable.")
			return
		}
		showUi(player, ship, integration)
	}

	fun openCargoPlacer(player: Player, ship: ActiveControlledStarship, sign: Sign) {
		if (!validateAccess(player, ship)) return
		// Keep progress and cancellation attached to the terminal that started the operation.
		if (runtimes[ship.dataId] == null && ship.dataId !in pendingOperations) {
			register(ship, integrationFor(ship, sign))
		}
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
			},
			slots = { discoverShipSlots(ship) }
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
		if (runtime?.state?.status == OperationStatus.UNLOADING.name) failOperation(key, forfeitLoading = false)
		else runtimes.remove(key)
		unregister(ship)
	}

	private fun recoverCargoPlacer(ship: ActiveControlledStarship) {
		if (ship.type !in SUPPORTED_SHIP_TYPES || runtimes.containsKey(ship.dataId)) return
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
		if (sign != null) register(ship, integrationFor(ship, sign))
		else failOperation(ship.dataId, forfeitLoading = true)
	}

	fun operationState(ship: ActiveControlledStarship): CargoOperationSnapshot? = operations[ship.dataId as Oid<*>]

	fun cargoSlots(ship: ActiveControlledStarship): List<CargoSlot> =
		if (ship.type == StarshipType.JUMP_FREIGHTER) {
			(integrations[ship.dataId]?.slots()?.distinctBy(::encodeSlot) ?: discoverShipSlots(ship))
		} else emptyList()

	fun availableSlotCount(ship: ActiveControlledStarship): Int {
		if (ship.type != StarshipType.JUMP_FREIGHTER || ship.hasPendingMovement || ship.isTeleporting) return 0
		return availableSlots(ship, ship.type.cargoCapacity(ship.initialBlockCount)).size
	}

	fun canBuyManualCargo(ship: ActiveControlledStarship, count: Int): Boolean =
		count > 0 && !isOperationActive(ship) && count <= availableSlotCount(ship)

	private fun availableSlots(ship: ActiveControlledStarship, requested: Int): List<CargoSlot> {
		var loadedCrates = 0
		var allBlocksLoaded = true
		ship.iterateBlocks { x, y, z ->
			val type = getBlockTypeSafe(ship.world, x, y, z)
			if (type == null) allBlocksLoaded = false
			else if (type.isShulkerBox) loadedCrates++
		}
		if (!allBlocksLoaded) return emptyList()
		val limit = remainingJumpFreighterCapacity(requested, loadedCrates)
		if (limit == 0) return emptyList()
		return reserveNonAdjacentSlots(emptyValidSlots(ship, cargoSlots(ship)), limit)
	}

	fun canStartLoading(player: Player, ship: ActiveControlledStarship, count: Int): Boolean {
		val key = ship.dataId as Oid<*>
		if (count <= 0 || ship.hasPendingMovement || ship.isTeleporting || !validateAccess(player, ship) || key in pendingOperations || operations[key]?.status in ACTIVE_STATUSES || operationStates[key]?.status in ACTIVE_STATUS_NAMES) return false
		if (integrations[key]?.sign() == null) return false
		return availableSlots(ship, count).size == count
	}

	fun validateExportContext(player: Player, ship: ActiveControlledStarship, city: TradeCityData): Boolean {
		if (!validateAccess(player, ship) || ActiveStarships[ship.dataId] !== ship) return false
		return nearbyCity(player, CityNPC.Type.EXPORTER)?.territoryId == city.territoryId
	}

	/** Places crates only after the paid operation is saved. */
	fun beginLoading(player: Player, ship: ActiveControlledStarship, crateItem: ItemStack, count: Int, onPersisted: (Boolean) -> Unit = {}): Boolean {
		if (!canStartLoading(player, ship, count)) return false
		val shipmentId = getShipmentItemId(crateItem) ?: return false

		val key = ship.dataId as Oid<*>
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
		val runtime = RuntimeOperation(ship, integration, state, items, slots, nextLoadAtNanos = System.nanoTime() + NANOS_PER_CRATE, ready = false)
		runtimes[key] = runtime
		val persistedState = state.copy(slotKeys = state.slotKeys.toList(), queuedItems = state.queuedItems.toList())
		try {
			dbWriter.execute {
				val saved = runCatching { CargoOperationData.save(persistedState) }
					.onFailure { log.error("Unable to persist cargo loading for ${ship.dataId}", it) }
					.isSuccess
				Tasks.sync {
					if (runtimes[key] === runtime) {
						if (saved) runtime.ready = true
						else failOperation(key, forfeitLoading = false)
					}
					onPersisted(saved)
				}
			}
		} catch (exception: Throwable) {
			log.error("Unable to queue Jump Freighter cargo loading persistence for ${ship.dataId}", exception)
			failOperation(key, forfeitLoading = false)
			return false
		}
		runCatching { updateDisplays(key) }.onFailure { log.error("Unable to update cargo displays for ${ship.dataId}", it) }
		return true
	}

	private fun recoverLoading(ship: ActiveControlledStarship, integration: CargoIntegration, state: CargoOperationData) {
		val key = ship.dataId as Oid<*>
		if (runtimes.containsKey(key)) return
		val items = runCatching {
			state.queuedItems.map { ItemStack.deserializeBytes(Base64.getDecoder().decode(it)) }
		}.getOrNull()
		val slots = state.slotKeys.mapNotNull(::decodeSlot)
		if (items == null || (items.size != 1 && items.size != state.total) || slots.size != state.total || slots.any { !ship.contains(it.piston.x, it.piston.y, it.piston.z) }) {
			failOperation(key, forfeitLoading = true)
			return
		}
		runtimes[key] = RuntimeOperation(ship, integration, state, items, slots, nextLoadAtNanos = System.nanoTime() + NANOS_PER_CRATE, ready = true)
		updateDisplays(key)
	}

	private fun showUi(player: Player, ship: ActiveControlledStarship, integration: CargoIntegration) {
		val key = ship.dataId as Oid<*>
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
		val name = operation?.type?.let { if (it == OperationType.LOADING) "Export / Loading" else "Import / Unloading" } ?: "Idle"
		val item = text("$name · $percent%", NamedTextColor.AQUA).toItemStack(Material.BARREL)
		item.editMeta { meta ->
			meta.lore(listOf(text(bar), text("$processed / $total crates"), text("$remain remaining")))
		}
		return item.makeGuiButton { _, viewer -> viewer.msg("&b$bar $percent% &7($processed/$total crates) &8| &7$remain remaining") }
	}

	private fun validateAccess(player: Player, ship: ActiveControlledStarship): Boolean {
		if (ship.type !in SUPPORTED_SHIP_TYPES) {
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
		val key = ship.dataId as Oid<*>
		if (ship.hasPendingMovement || ship.isTeleporting || operations[key]?.status in ACTIVE_STATUSES || operationStates[key]?.status in ACTIVE_STATUS_NAMES || !pendingOperations.add(key)) return false
		val candidates = cargoSlots(ship).mapNotNull { slot ->
			if (!ship.contains(slot.crate.x, slot.crate.y, slot.crate.z)) return@mapNotNull null
			if (!occupiedSlotValid(ship, slot)) return@mapNotNull null
			val item = readCrate(ship, slot) ?: return@mapNotNull null
			if (getShipmentItemId(item) == null) return@mapNotNull null
			item to slot
		}
		if (candidates.isEmpty()) {
			pendingOperations.remove(key)
			return false
		}
		val sources = candidates.map { (item, slot) ->
			val id = getShipmentItemId(item)!!
			ShipmentManager.CargoImportSource(
				item = { readCrate(ship, slot)?.takeIf { occupiedSlotValid(ship, slot) && getShipmentItemId(it) == id } },
				removeAfterImport = {
					Tasks.checkMainThread()
					val current = readCrate(ship, slot)
					val crateBlock = blockAt(ship, slot.crate)
					if (ship.hasPendingMovement || crateBlock == null || current == null || !occupiedSlotValid(ship, slot) || getShipmentItemId(current) != id) false
					else {
						crateBlock.setType(Material.AIR, false)
						ship.blocks.remove(blockKey(slot.crate.x, slot.crate.y, slot.crate.z))
						true
					}
				}
			)
		}
		ShipmentManager.prepareJumpFreighterImport(player, importer, sources, canContinue = {
			ActiveStarships[ship.dataId] === ship && player.world == ship.world && integration.sign() != null && importerAvailable(importer, player)
		}) { session ->
			if (key !in pendingOperations) return@prepareJumpFreighterImport
			if (session == null || session.total == 0) {
				pendingOperations.remove(key)
				if (player.isOnline) player.userError("No crates for ${importer.displayName} passed shipment validation.")
				return@prepareJumpFreighterImport
			}
			if (!player.isOnline || !revalidate(player, ship) || nearbyCity(player, CityNPC.Type.IMPORTER)?.territoryId != importer.territoryId) {
				pendingOperations.remove(key)
				return@prepareJumpFreighterImport
			}
			val state = CargoOperationData(
				shipId = ship.data._id as Oid<StarshipData>, owner = player.slPlayerId,
				operationType = OperationType.UNLOADING.name, status = OperationStatus.UNLOADING.name,
				processed = 0, total = session.total, startedAtMillis = System.currentTimeMillis(),
				updatedAtMillis = System.currentTimeMillis(), slotKeys = candidates.take(session.total).map { encodeSlot(it.second) },
				destinationTerritory = importer.territoryId.toString()
			)
			if (operations[key]?.status in ACTIVE_STATUSES) {
				pendingOperations.remove(key)
				return@prepareJumpFreighterImport
			}
			operationStates[key] = state
			operations[key] = snapshot(state)
			val runtime = RuntimeOperation(ship, integration, state, emptyList(), candidates.take(session.total).map { it.second }, session, ready = false)
			runtimes[key] = runtime
			pendingOperations.remove(key)
			updateDisplays(key)
			persist(state) { saved ->
				if (runtimes[key] !== runtime) return@persist
				if (!saved) failOperation(key, false) else runtime.ready = true
			}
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

	private fun reserveNonAdjacentSlots(candidates: List<CargoSlot>, count: Int): List<CargoSlot> {
		val selected = mutableListOf<CargoSlot>()
		val reserved = HashSet<Vec3i>()
		for (candidate in candidates) {
			if (candidate.crate in reserved) continue
			selected += candidate
			if (selected.size == count) break
			val (x, y, z) = candidate.crate
			for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
				reserved.add(Vec3i(x + dx, y + dy, z + dz))
			}
		}
		return selected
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
		val meta = item.itemMeta as? BlockStateMeta ?: return false
		val source = meta.blockState as? ShulkerBox ?: return false
		if (CargoCrates[item] == null || getShipmentItemId(item) == null) return false
		val data = item.type.createBlockData() as? Directional ?: return false
		data.facing = slot.pistonFacing
		val previous = crateBlock.state
		var placed = false
		try {
			crateBlock.setBlockData(data, false)
			val target = crateBlock.state as? ShulkerBox ?: return false
			target.snapshotInventory.contents = source.inventory.contents.map { it?.clone() }.toTypedArray()
			target.customName(meta.displayName())
			meta.persistentDataContainer.copyTo(target.persistentDataContainer, true)
			source.persistentDataContainer.copyTo(target.persistentDataContainer, true)
			if (!target.update(false, false)) return false
			ship.blocks.add(blockKey(slot.crate.x, slot.crate.y, slot.crate.z))
			placed = true
			return true
		} finally {
			if (!placed) previous.update(true, false)
		}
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
		operationLoop@ for ((key, runtime) in runtimes) try {
			if (!runtime.ready) continue
			if (ActiveStarships[runtime.ship.dataId] !== runtime.ship || runtime.integration.sign() == null) {
				failOperation(key, forfeitLoading = runtime.state.status == OperationStatus.LOADING.name)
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
						runtime.state.processed = session.processed
						runtime.state.updatedAtMillis = System.currentTimeMillis()
						operations[key] = snapshot(runtime.state)
						updateDisplays(key)
						runtime.ready = false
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
			val item = runtime.items.singleOrNull() ?: runtime.items[index]
			if (!alreadyPlaced && (existing != null || !placeCrate(runtime.ship, slot, item))) {
				log.warn("Jump Freighter cargo slot became invalid for ship ${runtime.ship.dataId}; stopping loading safely")
				failOperation(key, forfeitLoading = true)
				continue@operationLoop
			}
			runtime.state.processed++
			runtime.state.updatedAtMillis = System.currentTimeMillis()
			runtime.nextLoadAtNanos = System.nanoTime() + NANOS_PER_CRATE
			operations[key] = snapshot(runtime.state)
			updateDisplays(key)
			runtime.ready = false
			persist(runtime.state) { saved ->
				if (runtimes[key] !== runtime) return@persist
				if (!saved) failOperation(key, forfeitLoading = true)
				else if (runtime.state.processed >= runtime.state.total) completeOperation(key, runtime)
				else runtime.ready = true
			}
		} catch (exception: Throwable) {
			log.error("Unexpected error while processing Jump Freighter operation ${runtime.state._id}", exception)
			failOperation(key, forfeitLoading = runtime.state.operationType == OperationType.LOADING.name)
		}
	}

	private fun completeOperation(key: Oid<*>, runtime: RuntimeOperation) {
		runtime.state.status = OperationStatus.COMPLETED.name
		runtime.state.queuedItems = emptyList()
		runtime.state.updatedAtMillis = System.currentTimeMillis()
		operations[key] = snapshot(runtime.state)
		runtimes.remove(key)
		if (runtime.state.processed > 0) runtime.ship.calculateHitbox()
		persist(runtime.state)
		runtime.importSession?.finish(stopped = false)
		updateDisplays(key, clearHud = true)
	}

	private fun failOperation(key: Oid<*>, forfeitLoading: Boolean) {
		val state = operationStates[key] ?: return
		val remaining = (state.total - state.processed).coerceAtLeast(0)
		state.status = OperationStatus.FAILED.name
		state.updatedAtMillis = System.currentTimeMillis()
		state.queuedItems = emptyList()
		operations[key] = snapshot(state)
		val runtime = runtimes.remove(key)
		if (runtime != null && state.processed > 0) runtime.ship.calculateHitbox()
		persist(state)
		runtime?.importSession?.finish(stopped = true)
		if (forfeitLoading && state.operationType == OperationType.LOADING.name && remaining > 0) {
			forfeitQueuedShipment(state, remaining)
		}
		updateDisplays(key, clearHud = true)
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

	private fun forfeitQueuedShipment(state: CargoOperationData, amount: Int) {
		val shipmentId = state.shipmentId ?: return
		runCatching {
			dbWriter.execute {
				if (!CargoCrateShipment.forfeitOnce(shipmentId, amount, state._id.toString())) {
					log.warn("Could not reconcile forfeited Jump Freighter shipment quantity for operation ${state._id}")
				}
			}
		}.onFailure { log.error("Unable to queue Jump Freighter shipment forfeiture for ${state._id}", it) }
	}

	private fun updateDisplays(key: Oid<*>, clearHud: Boolean = false) {
		val state = operations[key]
		integrations[key]?.updatePercent(state?.percent, state?.status ?: OperationStatus.IDLE)
		integrations[key]?.sign()?.let { sign ->
			val percent = if (state == null || clearHud) null else state.percent
			val line = if (percent == null) "" else "${ProgressMultiblock.formatProgressString(percent / 100.0)}%"
			sign.getSide(Side.FRONT).line(3, text(line))
			sign.update(false, false)
		}
		panels[key]?.forEach { it.setItem(4, statusButton(key)) }
		val ship = ActiveStarships.all().firstOrNull { (it as? ActiveControlledStarship)?.dataId == key } as? ActiveControlledStarship ?: return
		val pilot = ship.playerPilot ?: return
		if (clearHud || state?.status !in ACTIVE_STATUSES) {
			pilot.sendActionBar(empty())
			return
		}
		val bar = "[" + "█".repeat(state!!.percent / 10) + "░".repeat(10 - state.percent / 10) + "]"
		val remain = if (state.processed == 0) "--:--" else formatTime(state.remainingMillis)
		val label = if (state.type == OperationType.LOADING) "Export" else "Import"
		pilot.sendActionBar(text("$label $bar ${state.percent}% · ${state.processed}/${state.total} · $remain", NamedTextColor.AQUA))
	}

	private fun stop(ship: ActiveControlledStarship, player: Player) {
		if (ship.type !in SUPPORTED_SHIP_TYPES || validateAccess(player, ship).not()) return
		val key = ship.dataId as Oid<*>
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
		persist(state)
		if (state.operationType == OperationType.LOADING.name && remaining > 0) forfeitQueuedShipment(state, remaining)
		runtime?.importSession?.finish(stopped = true)
		updateDisplays(key, clearHud = true)
	}

	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
	fun onTranslate(event: StarshipTranslateEvent) {
		if (event.starship.type in SUPPORTED_SHIP_TYPES && isOperationActive(event.starship)) event.isCancelled = true
	}

	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
	fun onRotate(event: StarshipRotateEvent) {
		if (event.starship.type in SUPPORTED_SHIP_TYPES && isOperationActive(event.starship)) event.isCancelled = true
	}

	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
	fun onRelease(event: StarshipReleaseEvent) {
		if (event.starship.type in SUPPORTED_SHIP_TYPES && isOperationActive(event.starship)) event.isCancelled = true
	}

	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
	fun onUnpilot(event: StarshipUnpilotEvent) {
		if (event.starship.type in SUPPORTED_SHIP_TYPES && isOperationActive(event.starship)) event.isCancelled = true
	}

	private fun isOperationActive(ship: ActiveStarship): Boolean {
		if (ship.type !in SUPPORTED_SHIP_TYPES) return false
		val key = (ship as? ActiveControlledStarship)?.dataId as? Oid<*> ?: return false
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
