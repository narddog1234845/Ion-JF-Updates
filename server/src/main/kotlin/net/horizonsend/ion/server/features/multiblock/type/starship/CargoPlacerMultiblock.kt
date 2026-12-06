package net.horizonsend.ion.server.features.multiblock.type.starship

import net.horizonsend.ion.common.extensions.userError
import net.horizonsend.ion.server.core.registration.keys.CustomBlockKeys
import net.horizonsend.ion.server.features.economy.cargotrade.JumpFreighterCargoAutomation
import net.horizonsend.ion.server.features.multiblock.Multiblock
import net.horizonsend.ion.server.features.multiblock.MultiblockAccess
import net.horizonsend.ion.server.features.multiblock.shape.MultiblockShape
import net.horizonsend.ion.server.features.multiblock.type.DisplayNameMultilblock
import net.horizonsend.ion.server.features.multiblock.type.InteractableMultiblock
import net.horizonsend.ion.server.features.multiblock.util.PrepackagedPreset
import net.horizonsend.ion.server.features.starship.active.ActiveControlledStarship
import net.horizonsend.ion.server.features.starship.active.ActiveStarships
import net.horizonsend.ion.server.miscellaneous.utils.coordinates.RelativeFace
import net.horizonsend.ion.server.miscellaneous.utils.getFacing
import net.kyori.adventure.text.Component.text
import net.kyori.adventure.text.format.NamedTextColor.AQUA
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.Sign
import org.bukkit.block.data.Bisected
import org.bukkit.block.data.type.Stairs
import org.bukkit.block.data.type.WallSign
import org.bukkit.entity.Player
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import java.util.UUID

object CargoPlacerMultiblock : Multiblock(), InteractableMultiblock, DisplayNameMultilblock {
	override val name = "Cargoplacer"
	override val displayName = text("Cargo Placer")
	override val description = text("Transfers trade cargo using the sticky piston slots on the piloted ship.")
	override val signText = createSignText(text("Cargo Placer", AQUA), null, null, null)
	private val interactions = CargoPlacerInteractions()

	// Bottom to top, with each row of a layer going inward from the sign's backing block.
	private val layers = listOf(
		listOf("TCPCT", "CISIC", "CSGSC", "CISIC", "TCCCT"),
		listOf("ZCSCZ", "CISIC", "SSGSS", "CISIC", "ZCSCZ"),
		listOf("CSGSC", "SSGSS", "GGLGG", "SSGSS", "CSGSC"),
		listOf("ZCSCZ", "CISIC", "SSGSS", "CISIC", "ZCSCZ"),
		listOf("BCCCB", "CISIC", "CSGSC", "CISIC", "BCCCB")
	)

	override fun matchesUndetectedSign(sign: Sign): Boolean =
		sign.blockData is WallSign && super.matchesUndetectedSign(sign)

	override fun MultiblockShape.buildStructure() {
		val casing = CustomBlockKeys.NETHERITE_CASING.getValue()
		val vanadium = CustomBlockKeys.VANADIUM_BLOCK.getValue()
		val zircon = CustomBlockKeys.ZIRCON_BLOCK.getValue()
		layers.forEachIndexed { height, layer ->
			layer.forEachIndexed { depth, row ->
				row.forEachIndexed { column, material ->
					val requirement = at(column - 2, height - 1, depth)
					when (material) {
						'C' -> requirement.customBlock(casing)
						'S' -> requirement.customBlock(vanadium)
						'Z' -> requirement.customBlock(zircon)
						'I' -> requirement.type(Material.IRON_BLOCK)
						'G' -> requirement.type(Material.BLACK_STAINED_GLASS)
						'L' -> requirement.type(Material.SEA_LANTERN)
						'P' -> requirement.type(Material.NOTE_BLOCK)
						'B', 'T' -> requirement.type(
							Material.STONE_BRICK_STAIRS,
							PrepackagedPreset.stairs(
								if (depth == 0) RelativeFace.FORWARD else RelativeFace.BACKWARD,
								if (material == 'B') Bisected.Half.BOTTOM else Bisected.Half.TOP,
								Stairs.Shape.STRAIGHT
							)
						)
						else -> error("Unknown Cargo Placer block: $material")
					}
				}
			}
		}
	}

	override fun onSignInteract(sign: Sign, player: Player, event: PlayerInteractEvent) {
		if (event.action != Action.RIGHT_CLICK_BLOCK || event.hand != EquipmentSlot.HAND) return
		event.isCancelled = true
		if (!interactions.accept(Bukkit.getCurrentTick(), player.uniqueId, sign.location)) return

		val ship = ActiveStarships.findByPilot(player)
		if (ship == null || !isOnShip(sign, ship)) {
			player.userError("Pilot the ship that contains this Cargo Placer to use it.")
			return
		}
		JumpFreighterCargoAutomation.openCargoPlacer(player, ship, sign)
	}

	internal fun isOnShip(sign: Sign, ship: ActiveControlledStarship): Boolean {
		if (sign.world != ship.world || !ship.contains(sign.x, sign.y, sign.z) || sign.blockData !is WallSign) return false
		if (MultiblockAccess.getStored(sign, checkStructure = false) !== this) return false
		val origin = getOriginLocation(sign)
		val inward = sign.getFacing().oppositeFace
		return shape.getRequirementMap(inward).keys.all { offset ->
			ship.contains(origin.x + offset.x, origin.y + offset.y, origin.z + offset.z)
		}
	}
}

/** A repeated packet or dispatch for the same player and sign in one tick runs once. */
internal class CargoPlacerInteractions {
	private var currentTick = Int.MIN_VALUE
	private val handled = HashSet<Pair<UUID, Location>>()

	fun accept(tick: Int, player: UUID, sign: Location): Boolean {
		if (currentTick != tick) {
			currentTick = tick
			handled.clear()
		}
		return handled.add(player to sign)
	}
}
