package net.horizonsend.ion.server.features.economy.cargotrade

import net.horizonsend.ion.server.features.economy.cargotrade.JumpFreighterCargoAutomation.CargoSlot
import net.horizonsend.ion.server.miscellaneous.utils.Tasks
import net.horizonsend.ion.server.miscellaneous.utils.coordinates.Vec3i
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.ShulkerBox
import org.bukkit.block.data.Directional
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.persistence.PersistentDataType

/** Writes only the already validated cargo position and keeps the boxed item's metadata. */
internal fun placeBoxedCargo(block: Block, facing: BlockFace, item: ItemStack): Boolean {
	Tasks.checkMainThread()
	if (!block.type.isAir) return false
	val meta = item.itemMeta as? BlockStateMeta ?: return false
	val source = meta.blockState as? ShulkerBox ?: return false
	val data = item.type.createBlockData() as? Directional ?: return false
	data.facing = facing

	val previous = block.state
	var placed = false
	try {
		block.setBlockData(data, false)
		val target = block.state as? ShulkerBox ?: return false
		target.snapshotInventory.contents = source.inventory.contents.map { it?.clone() }.toTypedArray()
		target.customName(meta.displayName())
		meta.persistentDataContainer.copyTo(target.persistentDataContainer, true)
		source.persistentDataContainer.copyTo(target.persistentDataContainer, true)
		placed = target.update(false, false)
		return placed
	} finally {
		if (!placed) previous.update(true, false)
	}
}

internal fun removeBoxedCargo(block: Block, shipmentKey: NamespacedKey, expectedShipment: String): Boolean {
	Tasks.checkMainThread()
	val box = block.state as? ShulkerBox ?: return false
	if (box.persistentDataContainer.get(shipmentKey, PersistentDataType.STRING) != expectedShipment) return false
	block.setType(Material.AIR, false)
	return true
}

internal fun reserveNonAdjacentSlots(candidates: List<CargoSlot>, count: Int): List<CargoSlot> {
	if (count <= 0) return emptyList()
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

/** The next load is spaced from the actual placement, so lag never produces catch-up bursts. */
internal const val CARGO_LOAD_INTERVAL_NANOS = (1_000_000_000L + 5L) / 6L

internal fun nextCargoLoadAt(placedAtNanos: Long): Long = placedAtNanos + CARGO_LOAD_INTERVAL_NANOS
