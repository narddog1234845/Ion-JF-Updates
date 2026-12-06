package net.horizonsend.ion.server.miscellaneous.utils

import com.google.common.cache.CacheBuilder
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Coalesces repeated events for the same player and target until the input goes quiet. */
internal class InteractionDebounce<T : Any>(private val quietTicks: Int) {
	private val lastUse = CacheBuilder.newBuilder().expireAfterAccess(2, TimeUnit.SECONDS)
		.build<Pair<UUID, T>, Int>()

	fun accept(tick: Int, player: UUID, target: T): Boolean {
		val key = player to target
		val previous = lastUse.getIfPresent(key)
		lastUse.put(key, tick)
		return previous == null || tick - previous >= quietTicks
	}
}
