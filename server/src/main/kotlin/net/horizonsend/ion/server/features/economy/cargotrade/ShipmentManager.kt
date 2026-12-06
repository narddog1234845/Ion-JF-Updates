package net.horizonsend.ion.server.features.economy.cargotrade

import net.horizonsend.ion.common.database.Oid
import net.horizonsend.ion.common.database.schema.economy.CargoCrate
import net.horizonsend.ion.common.database.schema.economy.CargoCrateShipment
import net.horizonsend.ion.common.database.schema.nations.CapturableStation
import net.horizonsend.ion.common.database.schema.nations.Nation
import net.horizonsend.ion.common.database.schema.nations.RegionalObjective
import net.horizonsend.ion.common.database.schema.nations.RegionalObjectiveType
import net.horizonsend.ion.common.database.schema.nations.Settlement
import net.horizonsend.ion.common.database.schema.nations.Territory
import net.horizonsend.ion.common.database.schema.starships.PlayerStarshipData
import net.horizonsend.ion.common.extensions.information
import net.horizonsend.ion.common.extensions.serverError
import net.horizonsend.ion.common.extensions.userError
import net.horizonsend.ion.common.extensions.userErrorAction
import net.horizonsend.ion.common.utils.miscellaneous.randomDouble
import net.horizonsend.ion.common.utils.miscellaneous.toCreditsString
import net.horizonsend.ion.common.utils.text.deserializeComponent
import net.horizonsend.ion.common.utils.text.legacyAmpersand
import net.horizonsend.ion.common.utils.text.miniMessage
import net.horizonsend.ion.common.utils.text.ofChildren
import net.horizonsend.ion.common.utils.text.toComponent
import net.horizonsend.ion.server.core.IonServerComponent
import net.horizonsend.ion.server.features.cache.PlayerCache
import net.horizonsend.ion.server.features.cache.trade.CargoCrates
import net.horizonsend.ion.server.features.economy.city.TradeCities
import net.horizonsend.ion.server.features.economy.city.TradeCityData
import net.horizonsend.ion.server.features.economy.city.TradeCityType
import net.horizonsend.ion.server.features.gui.GuiText
import net.horizonsend.ion.server.features.nations.DominionTerritoryBuffTypes
import net.horizonsend.ion.server.features.nations.region.Regions
import net.horizonsend.ion.server.features.nations.region.types.RegionDominionTerritory
import net.horizonsend.ion.server.features.nations.region.types.RegionRegionalObjective
import net.horizonsend.ion.server.features.nations.region.types.RegionTerritory
import net.horizonsend.ion.server.features.progression.SLXP
import net.horizonsend.ion.server.features.progression.achievements.Achievement
import net.horizonsend.ion.server.features.progression.achievements.rewardAchievement
import net.horizonsend.ion.server.features.space.Space
import net.horizonsend.ion.server.features.starship.DeactivatedPlayerStarships
import net.horizonsend.ion.server.features.starship.StarshipComputers
import net.horizonsend.ion.server.features.starship.StarshipType
import net.horizonsend.ion.server.features.starship.TypeCategory
import net.horizonsend.ion.server.features.starship.active.ActiveControlledStarship
import net.horizonsend.ion.server.features.starship.active.ActiveStarships
import net.horizonsend.ion.server.features.world.IonWorld
import net.horizonsend.ion.server.features.world.IonWorld.Companion.ion
import net.horizonsend.ion.server.gui.invui.misc.util.input.TextInputMenu.Companion.openInputMenu
import net.horizonsend.ion.server.gui.invui.misc.util.input.validator.ValidatorResult
import net.horizonsend.ion.server.gui.invui.utils.buttons.makeGuiButton
import net.horizonsend.ion.server.gui.invui.utils.setTitle
import net.horizonsend.ion.server.miscellaneous.registrations.persistence.NamespacedKeys
import net.horizonsend.ion.server.miscellaneous.utils.Notify
import net.horizonsend.ion.server.miscellaneous.utils.SLTextStyle
import net.horizonsend.ion.server.miscellaneous.utils.Tasks
import net.horizonsend.ion.server.miscellaneous.utils.VaultPayments
import net.horizonsend.ion.server.miscellaneous.utils.findVaultPayments
import net.horizonsend.ion.server.miscellaneous.utils.action
import net.horizonsend.ion.server.miscellaneous.utils.aqua
import net.horizonsend.ion.server.miscellaneous.utils.bold
import net.horizonsend.ion.server.miscellaneous.utils.coordinates.Vec3i
import net.horizonsend.ion.server.miscellaneous.utils.getBlockTypeSafe
import net.horizonsend.ion.server.miscellaneous.utils.isPilot
import net.horizonsend.ion.server.miscellaneous.utils.msg
import net.horizonsend.ion.server.miscellaneous.utils.orNull
import net.horizonsend.ion.server.miscellaneous.utils.red
import net.horizonsend.ion.server.miscellaneous.utils.slPlayerId
import net.horizonsend.ion.server.miscellaneous.utils.updateDisplayName
import net.horizonsend.ion.server.miscellaneous.utils.updateLore
import net.horizonsend.ion.server.miscellaneous.utils.updatePersistentDataContainer
import net.kyori.adventure.text.Component.text
import net.kyori.adventure.text.format.NamedTextColor.AQUA
import net.kyori.adventure.text.format.NamedTextColor.DARK_AQUA
import net.kyori.adventure.text.format.NamedTextColor.DARK_GREEN
import net.kyori.adventure.text.format.NamedTextColor.DARK_PURPLE
import net.kyori.adventure.text.format.NamedTextColor.GRAY
import net.kyori.adventure.text.format.NamedTextColor.GREEN
import net.kyori.adventure.text.format.NamedTextColor.RED
import net.kyori.adventure.text.format.NamedTextColor.YELLOW
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.block.ShulkerBox
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.block.Action
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.entity.ItemSpawnEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.persistence.PersistentDataType
import org.bukkit.util.Vector
import org.litote.kmongo.eq
import xyz.xenondevs.invui.gui.PagedGui
import xyz.xenondevs.invui.item.impl.AbstractItem
import xyz.xenondevs.invui.window.Window
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

object ShipmentManager : IonServerComponent() {
	data class CargoImportSource(val slotKey: String, val item: () -> ItemStack?, val slotToken: () -> String?, val removeAfterImport: () -> Boolean)

	class JumpFreighterImportSession internal constructor(
		private val player: Player,
		private val city: TradeCityData,
		private val sources: List<CargoImportSource>,
		private val deliveries: Map<String, Delivery>,
		private val canContinue: () -> Boolean
	) {
		private val updatedShipments = mutableSetOf<String>()
		var processed: Int = 0
			private set
		val total: Int get() = sources.size
		val slotKeys: List<String> get() = sources.map(CargoImportSource::slotKey)
		var failed: Boolean = false
			private set
		private var finished = false
		private var settlementAttempted = false

		fun halt() { finished = true }

		fun unsettledDeliveries(): Map<String, Int> =
			updatedShipments.associateWith { id -> deliveries.getValue(id).newDeliveredCrates }

		private fun importerIsAvailable(): Boolean = runCatching { canContinue() }
			.onFailure { log.error("Unable to revalidate importer ${city.displayName} during Jump Freighter import", it) }
			.getOrDefault(false)

		fun processNextAsync(onComplete: () -> Unit) {
			if (finished || failed) return onComplete()
			if (!importerIsAvailable()) { failed = true; return onComplete() }
			while (processed < sources.size) {
				val source = sources[processed]
				val item = source.item()
				val shipmentId = item?.let(ShipmentManager::getShipmentItemId)
				val delivery = shipmentId?.let(deliveries::get)
				if (item == null || delivery == null || delivery.totalCrates - delivery.oldDeliveredCrates - delivery.newDeliveredCrates <= 0) {
					processed++
					continue
				}
				val slotToken = source.slotToken() ?: run {
					failed = true
					return onComplete()
				}
				Tasks.async {
					val reserved = runCatching { CargoCrateShipment.addSold(delivery.id, 1, slotToken) }
						.onFailure { log.error("Unable to reserve shipment crate ${delivery.id} for import", it) }
						.getOrDefault(false)
					Tasks.sync {
						if (!reserved) {
							log.warn("Cargo shipment ${delivery.id} could not reserve delivery $slotToken.")
							failed = true
							onComplete()
							return@sync
						}
						if (finished) {
							Tasks.async {
								runCatching { CargoCrateShipment.removeSold(delivery.id, slotToken) }
									.onFailure { log.error("Unable to release shipment crate reservation ${delivery.id}", it) }
								Tasks.sync(onComplete)
							}
							return@sync
						}
						if (!importerIsAvailable()) {
							Tasks.async {
								runCatching { CargoCrateShipment.removeSold(delivery.id, slotToken) }
									.onFailure { log.error("Unable to release shipment crate reservation ${delivery.id}", it) }
								Tasks.sync { failed = true; onComplete() }
							}
							return@sync
						}
						val removed = runCatching { source.removeAfterImport() }
							.onFailure { log.error("Unable to remove imported crate from Jump Freighter slot for shipment ${delivery.id}", it) }
							.getOrDefault(false)
						if (!removed) {
							Tasks.async {
								runCatching { CargoCrateShipment.removeSold(delivery.id, slotToken) }
									.onFailure { log.error("Unable to release shipment crate reservation ${delivery.id}", it) }
								Tasks.sync { failed = true; onComplete() }
							}
							return@sync
						}
						delivery.newDeliveredCrates++
						updatedShipments += delivery.id
						processed++
						onComplete()
					}
				}
				return
			}
			onComplete()
		}

		fun settle(stopped: Boolean): Boolean {
			if (settlementAttempted) return false
			settlementAttempted = true
			val updated = updatedShipments.mapNotNull(deliveries::get)
			val paid = runCatching { settleCargoDeliveries(player, city, updated) }
				.onFailure { log.error("Freight payout requires reconciliation for ${player.uniqueId} at ${city.displayName}, deliveries: ${updated.associate { it.id to it.newDeliveredCrates }}", it) }
				.isSuccess
			if (!paid && player.isOnline) player.serverError("Cargo was delivered, but the payout could not be confirmed. Please contact staff.")
			if (paid && !stopped && player.isOnline) {
				val imported = updated.sumOf { it.newDeliveredCrates }
				if (imported > 0) {
					player msg "&dJump Freighter import complete at ${city.displayName}: &b$imported &dcrates delivered."
					player.rewardAchievement(Achievement.COMPLETE_CARGO_RUN)
				}
			}
			return paid
		}
	}

	fun prepareJumpFreighterImport(
		player: Player,
		city: TradeCityData,
		sources: List<CargoImportSource>,
		canContinue: () -> Boolean = { true },
		callback: (JumpFreighterImportSession?, String?) -> Unit
	) {
		if (findCargoEconomy() == null) return callback(null, CARGO_ECONOMY_UNAVAILABLE)
		val detected = runCatching { sources.mapNotNull { source -> source.item()?.let(::getShipmentItemId) }.toSet() }
			.getOrElse {
				log.error("Unable to inspect Jump Freighter cargo slots before import", it)
				callback(null, null)
				return
			}
		if (detected.isEmpty()) return callback(null, null)
		Tasks.async {
			try {
				val deliveries = fillShipmentInfo(detected, player, city, automated = true)
				Tasks.sync {
					val eligible = sources.filter { source ->
						val delivery = source.item()?.let(::getShipmentItemId)?.let(deliveries::get)
						delivery != null && delivery.destinationCity.territoryId == city.territoryId &&
							delivery.oldDeliveredCrates < delivery.totalCrates
					}
					if (eligible.isEmpty()) callback(null, null)
					else callback(JumpFreighterImportSession(player, city, eligible, deliveries, canContinue), null)
				}
			} catch (exception: Throwable) {
				log.error("Unable to validate Jump Freighter shipment destinations for ${city.displayName}", exception)
				Tasks.sync { callback(null, "Unable to verify shipments for ${city.displayName}. Try again shortly.") }
			}
		}
	}

	internal data class Delivery(
		val id: String,
		val crate: CargoCrate,
		var newDeliveredCrates: Int,
		var oldDeliveredCrates: Int,
		val totalCrates: Int,
		val crateCost: Double,
		val crateRevenue: Double,
		val originCity: TradeCityData,
		val destinationCity: TradeCityData,
		val isReturn: Boolean,
		val routeValue: Double
	)

	/** Applies the established shipment payout rules to crates already removed from their source. */
	private fun settleCargoDeliveries(player: Player, city: TradeCityData, deliveries: List<Delivery>) {
		if (deliveries.isEmpty()) return
		var revenue = 0.0
		var xp = 0.0
		for (delivery in deliveries) {
			val amount = delivery.newDeliveredCrates
			if (amount <= 0) continue
			val unitRevenue = if (delivery.isReturn) delivery.crateCost else delivery.crateRevenue
			val earned = unitRevenue * amount
			revenue += earned
			if (!delivery.isReturn) xp += balancing.importExport.baseCrateXP * amount
		}
		val tax = (revenue * city.tax).roundToInt()
		revenue -= tax
		val dominionBonus = revenue * DominionTerritoryBuffTypes.getCrateBonus(player)
		revenue += dominionBonus
		val playerNationId = PlayerCache[player].nationOid
		val playerRegion = player.world.ion.getSpaceRegion()
		val beaconPayments = mutableListOf<Pair<Oid<Nation>, Int>>()
		for (beacon in Regions.getAllOf<RegionRegionalObjective>()) {
			val beaconRegion = beacon.bukkitWorld?.ion?.getSpaceRegion() ?: continue
			if (beacon.type != RegionalObjectiveType.TAX_BEACON || beaconRegion != playerRegion) continue
			val beaconNationId = beacon.nation ?: continue
			if (beaconNationId == playerNationId) continue
			val beaconTax = (revenue * 0.10).roundToInt()
			revenue -= beaconTax
			beaconPayments += beaconNationId to beaconTax
		}
		if (revenue > 0) {
			val payments = checkNotNull(findVaultPayments()) { "Vault became unavailable before a cargo payout of $revenue" }
			check(payments.deposit(player, revenue)) { "Vault declined cargo payout of $revenue" }
		}
		if (xp > 0) SLXP.addAsync(player, (xp * randomDouble(balancing.importExport.minXPFactor, balancing.importExport.maxXPFactor)).roundToInt())
		Tasks.async { beaconPayments.forEach { (nation, amount) -> Nation.deposit(nation, amount) } }
		giveSettlementProfit(player.name, city, tax)
	}

	/*
	private data class TradeTimeLimitData(
		var trades: Int = 0,
		var firstTrade: Long = 0,
	)
	 */

	override fun onEnable() {
		regenerateShipmentsAsync()
	}

	data class ItemOwnerData(val player: UUID, val dropped: Long)

	/**
	 * A map of crate item entity ID to player.
	 * Expires after an hour.
	 */
	private var crateItemOwnershipMap = mutableMapOf<UUID, ItemOwnerData>()

	//private val playerCityTradeTimes = mutableMapOf<UUID, MutableMap<TradeCityData, TradeTimeLimitData>>()

	// Map of territory id to list of shipments
	private val shipments = ConcurrentHashMap<Oid<Territory>, List<UnclaimedShipment>>()

	/**
	 * Generates new shipments async, then updates the current shipment list with them.
	 * Synchronizes on ShippingShipmentGenerator.
	 */
	fun regenerateShipmentsAsync(callback: () -> Unit = {}) = Tasks.async {
		synchronized(ShipmentGenerator) {
			val generatedShipments = ShipmentGenerator.generateShipmentMap()

			Tasks.sync {
				shipments.clear()
				shipments.putAll(generatedShipments)

				callback()
			}
		}
	}

	/** @return A map of city territory ID to lists of unclaimed shipments */
	fun getShipmentMap(): Map<Oid<Territory>, List<UnclaimedShipment>> = shipments

	private fun getShipments(territoryId: Oid<Territory>): List<UnclaimedShipment> = shipments[territoryId] ?: listOf()

	fun openShipmentSelectMenu(player: Player, cityInfo: TradeCityData) = Tasks.async {
		openShipmentSelectMenu(player, cityInfo, null)
	}

	fun openJumpFreighterShipmentSelectMenu(player: Player, cityInfo: TradeCityData, ship: ActiveControlledStarship) {
		if (!JumpFreighterCargoAutomation.validateExportContext(player, ship, cityInfo)) return
		openShipmentSelectMenu(player, cityInfo, ship)
	}

	private fun openShipmentSelectMenu(player: Player, cityInfo: TradeCityData, ship: ActiveControlledStarship?) = Tasks.async {
		val gui = PagedGui.items()
			.setStructure(
				". . . . . . . . .",
				". . . . . . . . .",
				". . . . . . . . .",
				". . . . . . . . .",
			)
			.build()

		getShipments(cityInfo.territoryId).forEachIndexed { index, shipment: UnclaimedShipment ->
			if (shipment.isAvailable) {
				gui.setItem(index, 1, getCrateMenuItem(shipment, player, ship))
				gui.setItem(index, 2, getPlanetItem(shipment))
			}
		}

		val overlay = GuiText("")
			.add(text("City '${cityInfo.displayName}' Options:"), line = -1)
			.setSlotOverlay(
				"# # # # # # # # #",
				". . . . . . . . .",
				". . . . . . . . .",
				"# # # # # # # # #",
			)
			.build()

			Tasks.sync {
				Window.single()
					.setViewer(player)
					.setGui(gui)
					.setTitle(overlay)
					.build()
					.open()
			}
	}

	private fun getCrateMenuItem(shipment: UnclaimedShipment, player: Player, ship: ActiveControlledStarship?): AbstractItem {
		val item = CrateItems[CargoCrates[shipment.crate]]

		item.updateLore(getCrateItemLore(shipment).map { deserializeComponent(it, legacyAmpersand) })

		return item.makeGuiButton { _, _ ->
			player.closeInventory()
			openAmountPrompt(player, shipment, ship)
		}
	}

	private fun getCrateItemLore(shipment: UnclaimedShipment): List<String> {
		val destinationTerritory: RegionTerritory = Regions[shipment.to.territoryId]
		val destinationWorld = destinationTerritory.world


		return listOf(
			"${SLTextStyle.GRAY}Destination:" +
				" ${SLTextStyle.DARK_GREEN}${shipment.to.displayName}" +
				" on $destinationWorld",
			"${SLTextStyle.GRAY}Cost: ${SLTextStyle.DARK_PURPLE}${shipment.crateCost.toCreditsString()} per crate",
			"${SLTextStyle.GRAY}Days until expiry: ${SLTextStyle.LIGHT_PURPLE}${shipment.expiryDays}",
			aqua("Left click to accept!").bold().toLegacyText()
		)
	}

	private fun getPlanetItem(shipment: UnclaimedShipment): AbstractItem {
		return shipment.to.planetIcon.makeGuiButton { _, _ ->  }
	}

	private fun hasManualFreightShip(player: Player, origin: Oid<Territory>): Boolean {
		fun isAtExportCity(ship: PlayerStarshipData): Boolean {
			if (!JumpFreighterCargoAutomation.canUseFreightShipType(player, ship.starshipType) || !ship.isPilot(player)) return false

			val (x, y, z) = Vec3i(ship.blockKey)
			return getBlockTypeSafe(player.world, x, y, z) == StarshipComputers.COMPUTER_TYPE &&
				Regions.findFirstOf<RegionTerritory>(Vec3i(x, y, z).toLocation(player.world))?.id == origin
		}

		val piloted = ActiveStarships.findByPilot(player)
		if (piloted != null) {
			return piloted.world == player.world && JumpFreighterCargoAutomation.canUseFreightShipType(player, piloted.type.name)
		}

		// Manual buyers can leave their ship at the port before opening the NPC menu.
		return ActiveStarships.getInWorld(player.world).any { ship ->
			!ship.hasPendingMovement && !ship.isTeleporting && ship.playerPilot == null &&
				(ship.data as? PlayerStarshipData)?.let(::isAtExportCity) == true
		} || DeactivatedPlayerStarships.shipsInWorld(player.world).any { ship ->
			(ship as? PlayerStarshipData)?.let(::isAtExportCity) == true
		}
	}

	private fun manualQuantityRange(player: Player, origin: Oid<Territory>): IntRange {
		val usesFreightCapacity = hasManualFreightShip(player, origin)
		val capacity = if (usesFreightCapacity) MANUAL_FREIGHT_PURCHASE_LIMIT else StarshipType.entries
			.filter { it.canUse(player) && it.typeCategory == TypeCategory.TRADE_SHIP }
			.maxOfOrNull { it.cargoCapacity(it.maxSize) } ?: 0
		return shipmentQuantityRange(balancing.generator.minShipmentSize, balancing.generator.maxShipmentSize, capacity, usesFreightCapacity)
	}

	private fun openAmountPrompt(player: Player, shipment: UnclaimedShipment, ship: ActiveControlledStarship?) {
		val range = if (ship == null) manualQuantityRange(player, shipment.from.territoryId) else {
			if (!JumpFreighterCargoAutomation.validateExportContext(player, ship, shipment.from)) return
			shipmentQuantityRange(
				balancing.generator.minShipmentSize,
				balancing.generator.maxShipmentSize,
				JumpFreighterCargoAutomation.availableSlotCount(player, ship),
				useFullCapacity = true
			)
		}
		if (range.isEmpty()) {
			player.userError(if (ship == null) "You can't carry the minimum quantity for this shipment." else "This ship does not have enough empty cargo slots for this shipment.")
			return
		}

		player.openInputMenu(
			prompt = "Select amount of crates:".toComponent(),
			description = "Between ${range.first} and ${range.last}".toComponent(),
			inputValidator = ShipmentQuantityValidator(range)
		) { _, result ->
			if (result is ValidatorResult.ValidatorSuccessSingleEntry) giveShipment(player, shipment, result.result, ship)
		}
	}

	private fun giveShipment(player: Player, shipment: UnclaimedShipment, count: Int, ship: ActiveControlledStarship?) {
		Tasks.checkMainThread()
		val origin = shipment.from.territoryId
		val cost = getCost(shipment, count)
		val economy = getCargoEconomy(player) ?: return

		val affordable = runCatching { economy.has(player, cost) }.getOrElse {
			log.error("Cannot check cargo purchase balance for ${player.uniqueId}", it)
			return player.serverError("Cargo payments are temporarily unavailable.")
		}
		if (!affordable) return player.userError("You can't afford that shipment! It costs ${cost.toCreditsString()}")

		fun canFulfill(): Boolean {
			if (!player.isOnline) return false
			if (ship != null) {
				return count >= balancing.generator.minShipmentSize &&
					JumpFreighterCargoAutomation.validateExportContext(player, ship, shipment.from) &&
					JumpFreighterCargoAutomation.canStartLoading(player, ship, count)
			}
			return Regions.findFirstOf<RegionTerritory>(player.location)?.id == origin &&
				count in manualQuantityRange(player, origin)
		}
		if (!canFulfill()) return player.userError("This shipment cannot be purchased here with the current cargo capacity.")

		val reservation = shipment.reservation
		if (getShipments(origin).none { it === shipment }) return player.userError("This shipment offer has expired.")
		val claim = reservation.tryReserve() ?: return player.userError("This shipment is no longer available.")
		val playerId = player.slPlayerId
		player.closeInventory()

		Tasks.async {
			val now = Date()
			val expires = Date(now.time + TimeUnit.DAYS.toMillis(shipment.expiryDays.toLong()))
			val id = runCatching {
				CargoCrateShipment.create(playerId, shipment.crate, now, expires, origin, shipment.to.territoryId, count, cost, shipment.crateRevenue)
			}.getOrElse {
				log.error("Unable to create cargo shipment for $playerId", it)
				reservation.release(claim)
				Tasks.sync { if (player.isOnline) player.serverError("There was an error creating your shipment. Please try again.") }
				return@async
			}

			Tasks.sync {
				fun cancel(message: String, release: Boolean = true) {
					if (release) {
						reservation.release(claim)
						Tasks.async {
							runCatching { CargoCrateShipment.delete(id) }
								.onFailure { log.error("Unable to remove canceled cargo shipment $id", it) }
						}
					} else {
						reservation.complete(claim)
					}
					if (player.isOnline) player.userError(message)
				}

				val item = runCatching {
					if (!canFulfill()) null else createBoxedCrateItem(
						crateItem = withShipmentItemId(CrateItems[CargoCrates[shipment.crate]], id.toString()),
						shipment = shipment,
						shipmentId = id,
						expires = expires
					)
				}.getOrElse {
					log.error("Unable to prepare cargo shipment $id", it)
					return@sync cancel("There was an error preparing your shipment. You were not charged.")
				}
				if (item == null) return@sync cancel("Your location or available cargo slots changed. You were not charged.")

				val stillAffordable = runCatching { economy.has(player, cost) }.getOrElse {
					log.error("Cannot recheck balance for cargo shipment $id", it)
					return@sync cancel("Cargo payments are temporarily unavailable.")
				}
				if (!stillAffordable) return@sync cancel("You can't afford that shipment! It costs ${cost.toCreditsString()}")

				val payment = runCatching { economy.withdraw(player, cost) }.getOrElse {
					log.error("Unknown payment outcome for cargo shipment $id, player $playerId, amount $cost", it)
					return@sync cancel("The payment could not be confirmed. Please contact staff.", release = false)
				}
				if (!payment) {
					return@sync cancel("Payment failed. The shipment was not purchased.")
				}

				if (ship == null) {
					reservation.complete(claim)
					spawnCrateItems(player, item, count)
					sendAcceptedMessages(shipment, player, count)
					return@sync
				}

				fun cancelPaidPurchase() {
					val refunded = runCatching { economy.deposit(player, cost) }
						.onFailure { log.error("Failed to refund cargo shipment $id", it) }
						.getOrDefault(false)
					if (!refunded) log.error("Cargo shipment $id needs a refund of $cost for $playerId")
					val message = if (refunded) "Cargo loading could not start. Your payment was refunded."
					else "Cargo loading could not start and the refund could not be confirmed. Please contact staff."
					cancel(message, release = refunded)
				}

				val started = runCatching {
					JumpFreighterCargoAutomation.beginLoading(player, ship, item, count) { persisted ->
						if (!persisted) {
							log.error("Paid cargo shipment $id needs reconciliation for $playerId before any refund or loading")
							cancel("Your payment succeeded, but the loading checkpoint could not be confirmed. Please contact staff.", release = false)
						} else {
							reservation.complete(claim)
							if (player.isOnline) sendAcceptedMessages(shipment, player, count, automated = true)
						}
					}
				}.onFailure { log.error("Unable to start loading cargo shipment $id", it) }.getOrDefault(false)
				if (!started) cancelPaidPurchase()
			}
		}
	}

	private const val CARGO_ECONOMY_UNAVAILABLE = "Cargo payments are unavailable. Ask staff to check the Vault economy provider."

	private fun findCargoEconomy() = runCatching { findVaultPayments() }
		.onFailure { log.error("Cannot access the Vault economy for cargo trade", it) }
		.getOrNull()

	private fun getCargoEconomy(player: Player) = findCargoEconomy()
		.also { if (it == null) player.serverError(CARGO_ECONOMY_UNAVAILABLE) }

	private fun getCost(shipment: UnclaimedShipment, count: Int) = shipment.crateCost * count

	private fun spawnCrateItems(player: Player, crateItem: ItemStack, count: Int) {
		val time = System.currentTimeMillis()
		repeat(count) {
			val entity = player.world.dropItem(player.location, crateItem)
			crateItemOwnershipMap[entity.uniqueId] = ItemOwnerData(player.uniqueId, time)
			entity.isInvulnerable = true
			entity.velocity = Vector(0, 0, 0)
		}
	}

	private fun sendAcceptedMessages(shipment: UnclaimedShipment, player: Player, count: Int, automated: Boolean = false) {
		val costString = getCost(shipment, count).toCreditsString()
		val revenueString = (shipment.crateRevenue * count).toCreditsString()
		val planetName = Regions.get<RegionTerritory>(shipment.to.territoryId).world

		player msg "&2Accepted a shipment for &a$costString&2 to deliver &a$count Crates&2 " +
			"to &a${shipment.to.displayName}&2 on &a$planetName&2 " +
			"in exchange for a total revenue of &a$revenueString"

		if (!automated) player msg "&7&oThe items can only be picked up by you for one hour, " +
			"or until you pick them up (and drop them again), so move them to your ship!"

		log.info("${player.name} accepted a shipment for $costString to deliver $count Crates " +
			"to ${shipment.to.displayName} on $planetName " +
			"in exchange for a total revenue of $revenueString")
	}


	/**
	 * Called for when a player clicks an importer NPC.
	 * Goes through all crates in inventory and processes them and sells them.
	 */
	private val inventoryImports = mutableSetOf<UUID>()

	fun onImport(player: Player, city: TradeCityData) {
		val economy = getCargoEconomy(player) ?: return
		val shipmentIds = player.inventory.asSequence().filterNotNull().mapNotNull(::getShipmentItemId).toSet()
		if (shipmentIds.isEmpty()) {
			player.userErrorAction("No cargo crates with a mission in your inventory to import!")
			return
		}
		if (!inventoryImports.add(player.uniqueId)) return

		Tasks.async {
			val deliveries = runCatching { fillShipmentInfo(shipmentIds, player, city) }.getOrElse {
				log.error("Unable to validate cargo inventory for ${player.uniqueId}", it)
				Tasks.sync { inventoryImports.remove(player.uniqueId) }
				return@async
			}
			Tasks.sync {
				if (!player.isOnline) {
					inventoryImports.remove(player.uniqueId)
					return@sync
				}
				val cargo = player.inventory.contents.withIndex().mapNotNull { (index, item) ->
					if (item == null) return@mapNotNull null
					val delivery = getShipmentItemId(item)?.let(deliveries::get) ?: return@mapNotNull null
					Triple(delivery, index, item.clone())
				}.groupBy { it.first.id }
				Tasks.async {
					val reservations = cargo.mapNotNull { (id, items) ->
						val delivery = deliveries.getValue(id)
						val slots = items.take((delivery.totalCrates - delivery.oldDeliveredCrates).coerceAtLeast(0))
						val token = UUID.randomUUID().toString()
						if (slots.isEmpty()) return@mapNotNull null
						val reserved = runCatching { CargoCrateShipment.addSold(id, slots.size, token) }
							.onFailure { log.error("Unable to reserve inventory import $id ($token)", it) }
							.getOrDefault(false)
						if (reserved) Triple(delivery, slots, token) else null
					}
					Tasks.sync {
						inventoryImports.remove(player.uniqueId)
						val updated = reservations.mapNotNull { (delivery, slots, token) ->
							if (!player.isOnline || slots.any { (_, index, item) -> player.inventory.getItem(index) != item }) {
								Tasks.async {
									runCatching { CargoCrateShipment.removeSold(delivery.id, token, slots.size) }
										.onFailure { log.error("Unable to release inventory import ${delivery.id} ($token)", it) }
								}
								return@mapNotNull null
							}
							slots.forEach { (_, index, _) -> player.inventory.setItem(index, null) }
							delivery.newDeliveredCrates = slots.size
							delivery
						}
						if (updated.isEmpty()) return@sync
						finishInventoryImport(player, city, updated, economy)
					}
				}
			}
		}
	}

	private fun finishInventoryImport(
		player: Player,
		city: TradeCityData,
		updatedDeliveries: List<Delivery>,
		economy: VaultPayments
	) {
		var xp = updatedDeliveries.sumOf { if (it.isReturn) 0.0 else balancing.importExport.baseCrateXP * it.newDeliveredCrates }

		var totalRevenue = 0.0

		for (delivery in updatedDeliveries) {
			val crate = delivery.crate
			val amountImported = delivery.newDeliveredCrates

			val isReturn = delivery.isReturn
			val crateRevenue = if (isReturn) delivery.crateCost else delivery.crateRevenue
			val revenue = crateRevenue * amountImported
			val revenueString = revenue.toCreditsString()

			val originCityName = delivery.originCity.displayName
			val destinationCityName = delivery.destinationCity.displayName
			player msg "${if (isReturn) "&dReturned" else "&dDelivered"} &b$amountImported " +
				"${crate.color.legacyChatColor}${crate.name} &dCrates " +
				"from &1$originCityName " +
				"&d${if (!isReturn) "to " else "meant for "}&1$destinationCityName " +
				"&dearning &6$revenueString &dfor shipment with ID &3${delivery.id}"

			log.info("${player.name} ${if (isReturn) "returned" else "delivered"} $amountImported ${crate.name} Crates " +
				"from $originCityName " +
				"${if (!isReturn) "to " else "meant for "}$destinationCityName " +
				"earning $revenueString for shipment with ID ${delivery.id}")

			if (!isReturn) {
				val totalDelivered = delivery.newDeliveredCrates + delivery.oldDeliveredCrates
				val completed = totalDelivered >= delivery.totalCrates

				if (completed) {
					val overallRevenue = crateRevenue * totalDelivered
					player msg "&6Completed shipment (ID: ${delivery.id})! " +
						"Revenue: &e${overallRevenue.toCreditsString()}"

					val cost = delivery.crateCost * delivery.totalCrates
					val profit = overallRevenue - cost

					val costString = cost.toCreditsString()
					val profitString = profit.toCreditsString()
					player msg "&7(Cost was &b$costString&7, so the profit is ~&b$profitString&7)"
				} else {
					player msg "&2Crates Delivered: &a$totalDelivered out of ${delivery.totalCrates}"
					player msg "&2Current Revenue: &a$revenueString " +
						"$7&o(${crateRevenue.toCreditsString()} per crate)"
				}
			}

			totalRevenue += revenue
		}

		xp *= randomDouble(balancing.importExport.minXPFactor, balancing.importExport.maxXPFactor)

		val taxPercent = city.tax

		val tax = (totalRevenue * taxPercent).roundToInt()
		totalRevenue -= tax

		if (xp > 0) {
			SLXP.addAsync(player, xp.roundToInt())
		}

		val playernationid = PlayerCache[player].nationOid

		/*
		val capturedStationCount =
			min(CapturableStation.count(CapturableStation::nation eq playernationid).toInt(), 6)
		val siegeBonusPercent = capturedStationCount * 5
		val siegeBonus = totalRevenue * siegeBonusPercent / 100
		 */

		val dominionCrateBonus = DominionTerritoryBuffTypes.getCrateBonus(player)
		val dominionBonus = totalRevenue * dominionCrateBonus
		if (dominionBonus > 0) {
			player.information("Received ${(dominionCrateBonus * 100).toInt()}% (C$dominionBonus) bonus from owning dominion territory.")
			totalRevenue += dominionBonus
		}

		// Tax beacon passive tax collection
		val beacons = Regions.getAllOf<RegionRegionalObjective>()
		val playerRegion = player.world.ion.getSpaceRegion()
		for (beacon in beacons) {
			val taxBeaconRegion = beacon.bukkitWorld?.ion?.getSpaceRegion() ?: continue //likely failure point ig
			if (beacon.type == RegionalObjectiveType.TAX_BEACON && taxBeaconRegion == playerRegion) {
				val beaconNationId = beacon.nation
				if (beaconNationId != null && beaconNationId != playernationid) {
					val beaconTax = (totalRevenue * 0.10).roundToInt()
					totalRevenue -= beaconTax
					Nation.deposit(beaconNationId, beaconTax)
					player.information("Paid ${beaconTax.toCreditsString()} tax to the controlling nation of ${taxBeaconRegion.name}.")
				}
			}
		}

		/*
		player.information("Received $siegeBonusPercent% (C$siegeBonus) bonus from $capturedStationCount captured stations.")

		totalRevenue += siegeBonus
		 */

		if (totalRevenue > 0) {
			player msg "&1Revenue from all updated shipments, after tax: " +
				"&b${totalRevenue.toCreditsString()} &8(&c${tax.toCreditsString()} tax&8)"
		economy.deposit(player, totalRevenue)
			giveSettlementProfit(player.name, city, tax)
		}
		player.rewardAchievement(Achievement.COMPLETE_CARGO_RUN)
	}

	private fun giveSettlementProfit(playerName: String, city: TradeCityData, tax: Int) {
		if (city.type != TradeCityType.SETTLEMENT) {
			return
		}

		Tasks.async {
			val territory: RegionTerritory = Regions[city.territoryId]

			val settlementId = territory.settlement
				?: return@async log.warn("Failed to give cut of profit to ${city.displayName}")

			if (tax > 0) {
				Settlement.deposit(settlementId, tax)
				Notify.settlementCrossServer(
					settlementId = settlementId,
					message = miniMessage.deserialize("<gold>Your settlement received <yellow>${tax.toCreditsString()} <gold>from <aqua>$playerName's <gold>completion of a shipment to it.")
				)
			}
		}
	}

	/**
	 * Using the list of shipment ids, fills a map of shipment id to shipment data
	 */
	private fun fillShipmentInfo(
		shipments: Set<String>,
		player: Player,
		city: TradeCityData,
		automated: Boolean = false
	): Map<String, Delivery> {
		return shipments.mapNotNull { id ->
			val shipment: CargoCrateShipment = CargoCrateShipment.getByItemId(id) ?: run {
				log.warn("${player.name} has a crate with shipment id $id, but that id isn't in the database!")
				return@mapNotNull null
			}
			if (automated && shipment.destinationTerritory != city.territoryId) return@mapNotNull null

			val crateId = shipment.crate
			val crate = CargoCrates[crateId]

			val originTerritoryId = shipment.originTerritory
			val originTerritory: RegionTerritory = Regions[originTerritoryId]
			val from = TradeCities.getIfCity(originTerritory) ?: run {
				if (!automated) player msg red("The city this shipment came from is no longer a city!")
				return@mapNotNull null
			}

			val destinationTerritoryId = shipment.destinationTerritory
			val destinationTerritory: RegionTerritory = Regions[destinationTerritoryId]
			val to = TradeCities.getIfCity(destinationTerritory) ?: run {
				if (!automated) player msg red("The city this shipment was sent to is no longer a city!")
				return@mapNotNull null
			}

			val isReturn = !automated && from.territoryId == city.territoryId

			if (to.territoryId != city.territoryId && !isReturn) {
				player msg red("Shipment $id is for city ${to.displayName}, not ${city.displayName}!")
				return@mapNotNull null
			}

			val expires = shipment.expireTime

			if (expires.before(Date.from(Instant.now()))) {
				if (!automated) player msg red("Shipment $id already expired! Expire time: $expires")
				return@mapNotNull null
			}

			val sold = shipment.soldCrates
			val total = (shipment.totalCrates - shipment.forfeitedCrates).coerceAtLeast(0)
			val cost = shipment.crateCost
			val revenue = shipment.crateRevenue

			val routeValue = ShipmentGenerator.getRouteValue(
				originValue = crate.getValue(originTerritory.world),
				destinationValue = crate.getValue(destinationTerritory.world)
			)

			return@mapNotNull id to Delivery(id, crate, 0, sold, total, cost, revenue, from, to, isReturn, routeValue)
		}.toMap()
	}

	@EventHandler
	fun onPickup(event: EntityPickupItemEvent) {
		val itemOwnerData = crateItemOwnershipMap[event.item.uniqueId] ?: return
		val time = System.currentTimeMillis()
		val entity = event.entity
		if (itemOwnerData.player != entity.uniqueId && time - itemOwnerData.dropped < TimeUnit.HOURS.toMillis(1)) {
			event.isCancelled = true
			if (entity is Player) {
				val playerName = Bukkit.getPlayer(itemOwnerData.player)?.name ?: "an offline player"
				entity action "&cThat crate belongs to $playerName"
			}
		}
	}

	/**
	 * Applies this shipment ID to the provided item, crate or paper inside crate
	 **/
	private fun withShipmentItemId(item: ItemStack, shipmentId: String): ItemStack = item
		.clone()
		.updatePersistentDataContainer {
			set(NamespacedKeys.CARGO_CRATE, PersistentDataType.STRING, shipmentId)
		}

	fun getShipmentItemId(item: ItemStack): String? {
		return item.persistentDataContainer.get(NamespacedKeys.CARGO_CRATE, PersistentDataType.STRING)
	}

	/**
	 * Un box crates that are dropped so that they keep lore
	 */
	@EventHandler
	fun onDrop(event: ItemSpawnEvent) {
		val entity = event.entity
		entity.itemStack = unboxDroppedCrate(entity.itemStack)
	}

	/**
	 * Gives info to players who right click on crates
	 */
	@EventHandler
	fun onCrateClick(event: PlayerInteractEvent) {
		if (event.action != Action.RIGHT_CLICK_BLOCK) {
			return
		}

		val shulkerBox = event.clickedBlock?.state as? ShulkerBox ?: return

		// ignore if it's not a crate
		if (CargoCrates[shulkerBox] == null) {
			return
		}

		val name = shulkerBox.customName() ?: error("No name for shulker box clicked by ${event.player.name}")
        event.player.sendMessage(name)
		val lore: List<String> = shulkerBox.inventory.getItem(0)?.lore ?: return
		lore.forEach(event.player::sendMessage)
	}

	/**
	 * @param crateItem: Shulker box crate item, with a name and persistent data set of the shipment id
	 **/
	private fun createBoxedCrateItem(
		crateItem: ItemStack,
		shipment: UnclaimedShipment,
		shipmentId: Oid<CargoCrateShipment>,
		expires: Date
	): ItemStack {
		val destination: RegionTerritory = Regions[shipment.to.territoryId]
		val originSystemName = Space.planetNameCache[Regions.get<RegionTerritory>(shipment.from.territoryId).world].orNull()?.spaceWorldName
			?: Regions.get<RegionTerritory>(shipment.from.territoryId).world

		val destinationSystemName = Space.planetNameCache[destination.world].orNull()?.spaceWorldName
			?: destination.world

		val lore = mutableListOf(
			ofChildren(text("Shipping From: ", DARK_AQUA), text("${shipment.from.displayName} (${Regions.get<RegionTerritory>(shipment.from.territoryId)}, in system $originSystemName)", AQUA)),
			ofChildren(text("Shipping To: ", DARK_PURPLE), text("${shipment.to.displayName} ($destination), in system $destinationSystemName", GRAY)),
			ofChildren(text("Expires: ", RED), text("$expires", YELLOW)),
			ofChildren(text("Shipment ID: ", DARK_GREEN), text("$shipmentId", GREEN)),
		)

		crateItem.updateLore(lore)

		val crateItemMeta = crateItem.itemMeta as BlockStateMeta
		val shulkerBlockState = crateItemMeta.blockState
		val inventory = (shulkerBlockState as ShulkerBox).inventory

		val basePaperItem = ItemStack(Material.PAPER, 1)
			.updateDisplayName(CargoCrates[shipment.crate].name)
			.updateLore(lore)
			.updatePersistentDataContainer { set(NamespacedKeys.CARGO_CRATE, PersistentDataType.STRING, shipmentId.toString()) }

		val paperItemWithId = withShipmentItemId(basePaperItem, shipmentId.toString())
		inventory.addItem(paperItemWithId)

		shulkerBlockState.persistentDataContainer.set(NamespacedKeys.CARGO_CRATE, PersistentDataType.STRING, shipmentId.toString())

		crateItemMeta.blockState = shulkerBlockState
		crateItem.itemMeta = crateItemMeta

		return crateItem
	}

	private fun unboxDroppedCrate(itemStack: ItemStack): ItemStack {
		val itemMeta = itemStack.itemMeta as? BlockStateMeta ?: return itemStack

		val inventory = (itemMeta.blockState as? ShulkerBox)?.inventory ?: return itemStack

		val firstItem = inventory.getItem(0) ?: return itemStack

		itemStack.lore = firstItem.lore

		val shipmentId = getShipmentItemId(firstItem) ?: run {
			log.warn("Crate had item with no shipment ID")
			return itemStack
		}

		return withShipmentItemId(itemStack, shipmentId)
	}
}
