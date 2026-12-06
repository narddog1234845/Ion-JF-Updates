package net.horizonsend.ion.server.features.multiblock.type.starship

import com.google.common.cache.CacheBuilder
import org.bukkit.Location
import java.util.UUID
import java.util.concurrent.TimeUnit

/** One response per use gesture, including repeated use packets while holding right-click. */
internal class CargoPlacerInteractions {
	private val lastUse = CacheBuilder.newBuilder().expireAfterAccess(2, TimeUnit.SECONDS)
		.build<Pair<UUID, Location>, Int>()

	fun accept(tick: Int, player: UUID, sign: Location): Boolean {
		val key = player to sign
		val previous = lastUse.getIfPresent(key)
		lastUse.put(key, tick)
		return previous == null || tick - previous >= 5
	}
}
