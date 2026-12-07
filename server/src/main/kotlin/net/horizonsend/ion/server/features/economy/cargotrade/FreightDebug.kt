package net.horizonsend.ion.server.features.economy.cargotrade

import com.google.common.cache.CacheBuilder
import net.horizonsend.ion.common.extensions.userError
import net.horizonsend.ion.server.configuration.ConfigurationFiles
import net.horizonsend.ion.server.features.multiblock.MultiblockAccess
import net.horizonsend.ion.server.features.multiblock.type.starship.CargoPlacerMultiblock
import net.horizonsend.ion.server.features.nations.region.Regions
import net.horizonsend.ion.server.features.nations.region.types.RegionDominionTerritory
import net.horizonsend.ion.server.features.nations.region.types.RegionNPCSpaceStation
import net.horizonsend.ion.server.features.nations.region.types.RegionTerritory
import net.horizonsend.ion.server.features.starship.DeactivatedPlayerStarships
import net.horizonsend.ion.server.features.starship.active.ActiveStarships
import net.horizonsend.ion.server.features.world.IonWorld.Companion.hasFlag
import net.horizonsend.ion.server.features.world.WorldFlag
import net.horizonsend.ion.server.miscellaneous.utils.Tasks
import net.horizonsend.ion.server.miscellaneous.utils.coordinates.Vec3i
import net.horizonsend.ion.server.miscellaneous.utils.getBlockIfLoaded
import net.kyori.adventure.text.Component.text
import org.bukkit.Location
import org.bukkit.block.Sign
import org.bukkit.block.data.type.WallSign
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.Cancellable
import org.bukkit.event.entity.EntityExplodeEvent
import org.slf4j.LoggerFactory
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Optional, per-tester trace of the existing detonator path on a development server. */
internal object FreightDebug {
	private const val PERMISSION = "starlegacy.starshipdebug"
	private val log = LoggerFactory.getLogger(FreightDebug::class.java)
	private val targets = CacheBuilder.newBuilder().maximumSize(32).expireAfterWrite(5, TimeUnit.MINUTES).build<UUID, Target>()
	private val activeTraces = IdentityHashMap<Cancellable, Detonation>()

	private data class Target(val sign: Location, val required: Set<Vec3i>)

	fun isEnabled(): Boolean = ConfigurationFiles.featureFlags().freightDebug

	fun checkAccess(player: Player): Boolean {
		if (!player.hasPermission(PERMISSION)) {
			player.userError("Freight debugging requires $PERMISSION.")
			return false
		}
		if (!isEnabled()) {
			player.userError("Freight debugging is disabled on this server.")
			return false
		}
		return true
	}

	fun trace(player: Player) {
		if (!checkAccess(player)) return
		val sign = player.getTargetBlockExact(10)?.state as? Sign
		if (sign == null || !isCargoPlacer(sign)) return player.userError("Look at the Cargo Placer wall sign and try again.")
		val required = (CargoPlacerMultiblock.requiredBlockPositions(sign) + Vec3i(sign.location)).toSet()
		targets.put(player.uniqueId, Target(sign.location, required))
		player.sendMessage(text("Tracing your detonator events in ${sign.world.name} for five minutes. Cargo Placer at ${Vec3i(sign.location)}."))
	}

	fun stopTrace(player: Player) {
		if (!checkAccess(player)) return
		targets.invalidate(player.uniqueId)
		player.sendMessage(text("Cargo Placer trace stopped."))
	}

	fun traceDetonation(source: Entity?, event: EntityExplodeEvent): (() -> Unit)? {
		val player = source as? Player ?: return null
		val target = targets.getIfPresent(player.uniqueId) ?: return null
		if (target.sign.world != event.location.world || !isEnabled() || !player.hasPermission(PERMISSION)) return null
		return runCatching {
			val trace = Detonation(event, target)
			activeTraces[event] = trace
			val finish: () -> Unit = {
				activeTraces.remove(event)
				runCatching { trace.finish() }.onFailure { log.warn("Could not finish Cargo Placer detonator trace", it) }
			}
			finish
		}.onFailure { log.warn("Could not start Cargo Placer detonator trace", it) }.getOrNull()
	}

	fun recordCancellation(event: Cancellable, handler: String) {
		activeTraces[event]?.cancellations?.add(handler)
	}

	private class Detonation(private val event: EntityExplodeEvent, private val target: Target) {
		val cancellations = linkedSetOf<String>()
		private val candidates = event.blockList().filterNot { it.type.isAir }.toList()
		private val origin = event.entity.location
		private val before = terminalState(target.sign)
		private val regions = describeRegions(origin)
		private val signRegions = describeRegions(target.sign)

		fun finish() {
			val remaining = event.blockList()
			val requiredBefore = candidates.count { Vec3i(it.location) in target.required }
			val requiredAfter = remaining.count { Vec3i(it.location) in target.required }
			val destroyed = candidates.count { it.type.isAir }
			val handler = cancellations.joinToString().ifEmpty { if (event.isCancelled) "unattributed listener" else "none" }
			log.info("Detonator ${event.entity.uniqueId} origin=${origin.world.name} ${Vec3i(origin)} eventOrigin=${Vec3i(event.location)} " +
				"cancelled=${event.isCancelled} handlers=[$handler] originRegions=[$regions] terminalRegions=[$signRegions] " +
				"arena=${origin.world.hasFlag(WorldFlag.ARENA)} tradeWorld=${origin.world.hasFlag(WorldFlag.DOMINION_TRADE_WORLD)} " +
				"candidates=${candidates.size}/${remaining.size} requiredCandidates=$requiredBefore/$requiredAfter destroyed=$destroyed " +
				"terminalBefore=[$before] terminalAfter=[${terminalState(target.sign)}]")
			Tasks.syncDelay(25L) {
				if (!isEnabled()) return@syncDelay
				runCatching { log.info("Cargo Placer after detonator ${event.entity.uniqueId} ${terminalState(target.sign)}") }
					.onFailure { log.warn("Could not read Cargo Placer state after detonation", it) }
			}
		}
	}

	private fun isCargoPlacer(sign: Sign): Boolean = sign.blockData is WallSign &&
		(MultiblockAccess.getStored(sign, checkStructure = false) === CargoPlacerMultiblock || CargoPlacerMultiblock.matchesUndetectedSign(sign))

	private fun terminalState(location: Location): String {
		val world = location.world
		val (x, y, z) = Vec3i(location)
		val sign = getBlockIfLoaded(world, x, y, z)?.state as? Sign
		val valid = sign != null && isCargoPlacer(sign) && CargoPlacerMultiblock.signMatchesStructure(sign, loadChunks = false)
		val active = ActiveStarships.findByBlock(world, x, y, z)
		val ship = active?.data ?: DeactivatedPlayerStarships.getContaining(world, x, y, z)
		val operation = ship?.let { JumpFreighterCargoAutomation.describeOperation(it._id) } ?: "operation=none"
		return "sign=$x,$y,$z valid=$valid active=${active != null} piloted=${active?.playerPilot != null} ship=${ship?._id} $operation"
	}

	private fun describeRegions(location: Location): String = Regions.find(location).joinToString { region ->
		when (region) {
			is RegionTerritory -> "territory ${region.name} (${region.id}, protected=${region.isProtected})"
			is RegionNPCSpaceStation -> "NPC station ${region.name} (${region.id}, protected=${region.isProtected})"
			is RegionDominionTerritory -> "dominion ${region.name} (${region.id})"
			else -> "${region.javaClass.simpleName} (${region.id})"
		}
	}.ifEmpty { "none" }
}
