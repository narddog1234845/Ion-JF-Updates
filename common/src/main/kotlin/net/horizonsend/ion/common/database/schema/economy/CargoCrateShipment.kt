package net.horizonsend.ion.common.database.schema.economy

import net.horizonsend.ion.common.database.DbObject
import net.horizonsend.ion.common.database.Oid
import net.horizonsend.ion.common.database.OidDbObjectCompanion
import net.horizonsend.ion.common.database.objId
import net.horizonsend.ion.common.database.schema.misc.SLPlayerId
import net.horizonsend.ion.common.database.schema.nations.Territory
import org.litote.kmongo.and
import org.litote.kmongo.addToSet
import org.litote.kmongo.combine
import org.litote.kmongo.ensureIndex
import org.litote.kmongo.ensureUniqueIndex
import org.litote.kmongo.eq
import org.litote.kmongo.gte
import org.litote.kmongo.inc
import org.litote.kmongo.exists
import org.litote.kmongo.or
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import org.litote.kmongo.deleteOneById
import java.util.Date
import java.util.concurrent.TimeUnit

data class
CargoCrateShipment(
    override val _id: Oid<CargoCrateShipment> = objId(),
    /** For outdated ones, this is an int, for newer ones, it's the same as _id */
	val itemStoredId: String,
    val player: SLPlayerId,
    val crate: Oid<CargoCrate>,
    val claimTime: Date,
    val expireTime: Date,
    val originTerritory: Oid<Territory>,
    val destinationTerritory: Oid<Territory>,
    var soldCrates: Int,
    val totalCrates: Int,
    /** Purchase price for one crate, used when returning crates to the origin. */
    val crateCost: Double,
	val crateRevenue: Double,
	var forfeitedCrates: Int = 0,
	var forfeitureOperations: MutableSet<String> = mutableSetOf(),
	var deliveredSlotTokens: Set<String> = emptySet()
) : DbObject {
	companion object : OidDbObjectCompanion<CargoCrateShipment>(CargoCrateShipment::class, setup = {
		ensureUniqueIndex(CargoCrateShipment::itemStoredId)
		ensureIndex(CargoCrateShipment::crate)
		ensureIndex(CargoCrateShipment::originTerritory)
		ensureIndex(CargoCrateShipment::destinationTerritory)
	}) {
		fun create(
            player: SLPlayerId,
            crate: Oid<CargoCrate>,
            claimed: Date,
            expires: Date,
            from: Oid<Territory>,
            to: Oid<Territory>,
            total: Int,
            costPerCrate: Double,
            revenue: Double
		): Oid<CargoCrateShipment> {
			val id = objId<CargoCrateShipment>()
			val itemId = id.toString()
			col.insertOne(
				CargoCrateShipment(id, itemId, player, crate, claimed, expires, from, to, 0, total, costPerCrate, revenue)
			)
			return id
		}

		fun addSold(itemId: String, amount: Int, slotToken: String? = null): Boolean {
			if (amount <= 0) return false
			repeat(3) {
				val shipment = getByItemId(itemId) ?: return false
				if (shipment.soldCrates + shipment.forfeitedCrates + amount > shipment.totalCrates) return false
				val sold = inc(CargoCrateShipment::soldCrates, amount)
				val filter = and(
					CargoCrateShipment::itemStoredId eq itemId,
					CargoCrateShipment::soldCrates eq shipment.soldCrates,
					forfeitedCountMatches(shipment.forfeitedCrates)
				)
				if (col.updateOne(
						if (slotToken == null) filter else and(filter, Filters.ne(CargoCrateShipment::deliveredSlotTokens.name, slotToken)),
						if (slotToken == null) sold else combine(sold, Updates.addToSet(CargoCrateShipment::deliveredSlotTokens.name, slotToken))
					).modifiedCount == 1L) return true
			}
			return false
		}

		fun removeSold(itemId: String, slotToken: String, amount: Int = 1) {
			require(amount > 0)
			col.updateOne(
				and(
					CargoCrateShipment::itemStoredId eq itemId,
					CargoCrateShipment::soldCrates gte amount,
					Filters.eq(CargoCrateShipment::deliveredSlotTokens.name, slotToken)
				),
				combine(inc(CargoCrateShipment::soldCrates, -amount), Updates.pull(CargoCrateShipment::deliveredSlotTokens.name, slotToken))
			)
		}

		fun forfeitOnce(itemId: String, amount: Int, operationId: String): Boolean {
			if (amount <= 0) return true
			repeat(3) {
				val shipment = getByItemId(itemId) ?: return false
				if (operationId in shipment.forfeitureOperations) return true
				if (shipment.soldCrates + shipment.forfeitedCrates + amount > shipment.totalCrates) return false
				if (col.updateOne(
						and(
							CargoCrateShipment::itemStoredId eq itemId,
							CargoCrateShipment::soldCrates eq shipment.soldCrates,
							forfeitedCountMatches(shipment.forfeitedCrates)
						),
						combine(
							inc(CargoCrateShipment::forfeitedCrates, amount),
							addToSet(CargoCrateShipment::forfeitureOperations, operationId)
						)
					).modifiedCount == 1L) return true
			}
			return false
		}

		fun delete(id: Oid<CargoCrateShipment>) {
			col.deleteOneById(id)
		}

		fun getByItemId(itemStoredId: String): CargoCrateShipment? {
			return findOne(CargoCrateShipment::itemStoredId eq itemStoredId)
		}

		fun hasPurchasedFrom(player: SLPlayerId, territory: Oid<Territory>, timeLimitHours: Long): Boolean {
			val cutoffTime = Date(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(timeLimitHours))
			return !none(
				and(
					CargoCrateShipment::player eq player,
					CargoCrateShipment::originTerritory eq territory,
					CargoCrateShipment::claimTime gte cutoffTime
				)
			)
		}

		private fun forfeitedCountMatches(amount: Int) =
			if (amount == 0) or(CargoCrateShipment::forfeitedCrates eq 0, CargoCrateShipment::forfeitedCrates exists false)
			else CargoCrateShipment::forfeitedCrates eq amount
	}
}
