package net.horizonsend.ion.server.features.economy.cargotrade

import com.destroystokyo.paper.event.server.ServerTickEndEvent
import net.minecraft.server.MinecraftServer
import org.bukkit.Bukkit
import org.bukkit.plugin.Plugin
import java.util.concurrent.TimeUnit

private const val CARGO_LOADS_PER_SECOND = 6
private const val NANOS_PER_SECOND = 1_000_000_000L
internal const val CARGO_LOAD_INTERVAL_NANOS = (NANOS_PER_SECOND + CARGO_LOADS_PER_SECOND - 1) / CARGO_LOADS_PER_SECOND

internal class CargoLoadCadence(startNanos: Long) {
	private var nextLoadAt = startNanos + CARGO_LOAD_INTERVAL_NANOS
	private val recentPlacements = ArrayDeque<Long>(CARGO_LOADS_PER_SECOND)

	fun delayNanos(nowNanos: Long): Long {
		val rateLimitDelay = if (recentPlacements.size < CARGO_LOADS_PER_SECOND) 0L
			else NANOS_PER_SECOND - (nowNanos - recentPlacements.first())
		return maxOf(0L, nextLoadAt - nowNanos, rateLimitDelay)
	}

	fun placed(nowNanos: Long): Int {
		// Keep the deadline through small delays. Discard missed intervals after a stall instead of catching up.
		if (nowNanos - nextLoadAt >= CARGO_LOAD_INTERVAL_NANOS) nextLoadAt = nowNanos
		nextLoadAt += CARGO_LOAD_INTERVAL_NANOS
		val rollingCount = recentPlacements.count { nowNanos - it < NANOS_PER_SECOND } + 1
		if (recentPlacements.size == CARGO_LOADS_PER_SECOND) recentPlacements.removeFirst()
		recentPlacements.addLast(nowNanos)
		return rollingCount
	}
}

internal fun runCargoLoadBeforeNextTick(plugin: Plugin, event: ServerTickEndEvent, delayNanos: Long, load: () -> Unit) {
	if (delayNanos >= event.timeRemaining) return
	if (delayNanos == 0L) {
		load()
		return
	}
	val tick = Bukkit.getCurrentTick()
	val server = MinecraftServer.getServer()
	Bukkit.getAsyncScheduler().runDelayed(plugin, {
		// Use idle time after this tick has finished. If the wakeup arrives late, let the Bukkit ticker retry.
		server.execute {
			if (Bukkit.isPrimaryThread() && Bukkit.getCurrentTick() == tick && plugin.isEnabled) load()
		}
	}, delayNanos, TimeUnit.NANOSECONDS)
}
