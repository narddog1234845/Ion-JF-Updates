package net.horizonsend.ion.server.features.economy.city

import net.citizensnpcs.api.event.NPCRightClickEvent
import net.citizensnpcs.api.npc.NPC
import net.citizensnpcs.trait.LookClose
import net.citizensnpcs.trait.SkinTrait
import net.horizonsend.ion.common.database.Oid
import net.horizonsend.ion.common.database.schema.economy.CityNPC
import net.horizonsend.ion.common.database.schema.nations.Territory
import net.horizonsend.ion.common.extensions.userError
import net.horizonsend.ion.server.configuration.ConfigurationFiles
import net.horizonsend.ion.server.core.IonServerComponent
import net.horizonsend.ion.server.features.economy.bazaar.Bazaars
import net.horizonsend.ion.server.features.economy.bazaar.Merchants
import net.horizonsend.ion.server.features.economy.cargotrade.ShipmentManager
import net.horizonsend.ion.server.features.nations.region.Regions
import net.horizonsend.ion.server.features.npcs.NPCManager
import net.horizonsend.ion.server.features.npcs.isCitizensLoaded
import net.horizonsend.ion.server.miscellaneous.utils.InteractionDebounce
import net.horizonsend.ion.server.miscellaneous.utils.SLTextStyle
import net.horizonsend.ion.server.miscellaneous.utils.Skins
import net.horizonsend.ion.server.miscellaneous.utils.Tasks
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import java.util.UUID

/**
 * Manages NPCs for cities, handles the synchronization of them with the worlds
 */
object CityNPCs : IonServerComponent(true) {
	val manager = NPCManager(log, "CityNPCs")

	private val registrations = mutableMapOf<UUID, Registration>()
	private val npcClicks = InteractionDebounce<UUID>(quietTicks = 3)

	// keep track of territories with bazaar npcs
	var BAZAAR_CITY_TERRITORIES: Set<Oid<Territory>> = setOf()

	override fun onEnable() {
		if (!isCitizensLoaded) {
			log.warn("Citizens not loaded! No NPCs!")
			return
		} else {
			log.info("Citizens hooked!")
		}

		manager.enableRegistry()
		synchronizeNPCs()
	}

	override fun onDisable() {
		// Citizens doesn't clear entities properly on reload.
		// Our plugins are reload safe, so we must do it manually.
		registrations.clear()
		manager.disableRegistry()
	}

	private data class Registration(
		val type: CityNPC.Type,
		val territory: Oid<Territory>,
		var npc: NPC? = null
	)

	private data class NpcInfo(
		val id: Oid<CityNPC>,
		val registration: Registration,
		val location: Location,
		val skin: Skins.SkinData?
	)

	/**
	 * This methods removes all current tracked Citizens NPCs.
	 * Then, it creates new Citizens NPCs for every NPC in the database.
	 */
	fun synchronizeNPCsAsync(callback: (() -> Unit) = { }) {
		Tasks.async {
			synchronizeNPCs(callback)
		}
	}

	private fun synchronizeNPCs(callback: () -> Unit = { }) {
		if (!isCitizensLoaded) {
			return
		}

		val newBazaarTerritories = mutableSetOf<Oid<Territory>>()

		val npcInfo = CityNPC.all().map { npc ->
			if (npc.type == CityNPC.Type.BAZAAR) newBazaarTerritories.add(npc.territory)
			val territory = Regions.getTerritory(npc.territory)
			val world: World? = territory?.bukkitWorld
			if (world == null) log.warn("Cannot spawn city NPC ${npc._id} (${npc.type}): " +
				(territory?.let { "world ${it.world} is unloaded" } ?: "territory ${npc.territory} is missing"))
			val skin = world?.let { Skins.SkinData.fromBytes(npc.skinData) }
			NpcInfo(npc._id, Registration(npc.type, npc.territory), Location(world, npc.x, npc.y, npc.z), skin)
		}

		BAZAAR_CITY_TERRITORIES = newBazaarTerritories

		Tasks.sync {
			registrations.clear()
			manager.clearNPCs()

			val spawned = mutableSetOf<Oid<CityNPC>>()

			// create new NPCs and update the ID list
			npcInfo.forEachIndexed { index, info: NpcInfo ->
				val uuid = UUID.randomUUID()
				val registration = info.registration
				registrations[uuid] = registration
				val skin = info.skin ?: return@forEachIndexed
				val name = registration.type.displayName
				registration.npc = manager.createNPC(
					"${SLTextStyle.GOLD}$name",
					uuid,
					1000 + index,
					info.location,
					preCheck = { registrations[uuid] === registration && spawned.add(info.id) }
				) { npc ->
					npc.getOrAddTrait(SkinTrait::class.java).apply {
						setSkinPersistent(name, skin.signature, skin.value)
					}

					npc.getOrAddTrait(LookClose::class.java).apply {
						lookClose(true)
						setRealisticLooking(true)
					}

					npc.isProtected = true
				}

				log.debug("Registered city NPC ${info.id} ($uuid, $name) for territory ${registration.territory} at ${info.location}")
			}

			callback()
		}
	}

	internal fun findNearbyTradeNpc(location: Location, type: CityNPC.Type): TradeNpcLookup =
		selectTradeNpc(registrations.values.asSequence().filter { it.type == type }.map { resolve(it, location) })

	internal fun isTradeNpcAvailable(location: Location, type: CityNPC.Type, territory: Oid<Territory>): Boolean =
		registrations.values.any {
			it.type == type && it.territory == territory && resolve(it, location) is TradeNpcLookup.Found
		}

	private fun resolve(registration: Registration, location: Location): TradeNpcLookup {
		// A trade-world NPC can be registered to its backing territory from outside the normal territory polygon.
		val territory = Regions.getTerritory(registration.territory)
		val liveLocation = registration.npc?.takeIf { it.isSpawned }?.entity?.location
		return resolveTradeNpc(location, liveLocation, territory?.world, territory?.let(TradeCities::getIfCity))
	}

	@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
	fun onClickNPC(event: NPCRightClickEvent) {
		if (!ConfigurationFiles.featureFlags().economy) return

		val player: Player = event.clicker
		val npc: NPC = event.npc
		val registration = registrations[npc.uniqueId] ?: return
		if (!npcClicks.accept(Bukkit.getCurrentTick(), player.uniqueId, npc.uniqueId)) return
		val type = registration.type
		val cityInfo = when (val lookup = resolve(registration, player.location)) {
			is TradeNpcLookup.Found -> lookup.city
			is TradeNpcLookup.Unavailable -> {
				player.userError(lookup.message(type))
				return
			}
		}
		log.info("${player.name} clicked $type at ${cityInfo.displayName}")

		when (type) {
			CityNPC.Type.EXPORTER -> ShipmentManager.openShipmentSelectMenu(player, cityInfo)
			CityNPC.Type.IMPORTER -> ShipmentManager.onImport(player, cityInfo)
			CityNPC.Type.BAZAAR -> Bazaars.onClickBazaarNPC(player, cityInfo)
			CityNPC.Type.MERCHANT -> Merchants.onClickMerchantNPC(player, cityInfo)
		}
	}
}
