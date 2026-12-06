package net.horizonsend.ion.common.database.schema.economy

import net.horizonsend.ion.common.database.DbObject
import net.horizonsend.ion.common.database.Oid
import net.horizonsend.ion.common.database.OidDbObjectCompanion
import net.horizonsend.ion.common.database.objId
import net.horizonsend.ion.common.database.schema.misc.SLPlayerId
import net.horizonsend.ion.common.database.schema.starships.StarshipData
import org.litote.kmongo.ensureUniqueIndex
import org.litote.kmongo.eq
import org.litote.kmongo.setValue
import com.mongodb.client.model.UpdateOptions
import org.litote.kmongo.and
import org.litote.kmongo.combine

/** Durable checkpoint for the current cargo operation of one player Jump Freighter. */
data class JumpFreighterCargoOperation(
	override val _id: Oid<JumpFreighterCargoOperation> = objId(),
	val shipId: Oid<StarshipData>,
	var owner: SLPlayerId,
	var operationType: String,
	var status: String,
	var processed: Int,
	var total: Int,
	var startedAtMillis: Long,
	var updatedAtMillis: Long,
	var slotKeys: List<String> = emptyList(),
	var queuedItems: List<String> = emptyList(),
	var shipmentId: String? = null,
	var destinationTerritory: String? = null,
	val operationId: String = _id.toString(),
	var pendingForfeiture: Boolean = false,
	var unsettledDeliveries: Map<String, Int> = emptyMap(),
	var loadWorldId: String? = null,
	var loadComputerKey: Long? = null
) : DbObject {
	companion object : OidDbObjectCompanion<JumpFreighterCargoOperation>(JumpFreighterCargoOperation::class, setup = {
		ensureUniqueIndex(JumpFreighterCargoOperation::shipId)
	}) {
		fun getForShip(ship: Oid<StarshipData>): JumpFreighterCargoOperation? =
			findOne(JumpFreighterCargoOperation::shipId eq ship)

		/** Move the existing checkpoint in place so a recovery never makes a second paid queue. */
		fun reattach(expected: JumpFreighterCargoOperation, replacement: JumpFreighterCargoOperation): Boolean =
			col.updateOne(
				and(
					JumpFreighterCargoOperation::shipId eq expected.shipId,
					JumpFreighterCargoOperation::operationId eq expected.operationId,
					JumpFreighterCargoOperation::status eq expected.status,
					JumpFreighterCargoOperation::processed eq expected.processed
				),
				combine(
					setValue(JumpFreighterCargoOperation::shipId, replacement.shipId),
					setValue(JumpFreighterCargoOperation::status, replacement.status),
					setValue(JumpFreighterCargoOperation::updatedAtMillis, replacement.updatedAtMillis)
				)
			).modifiedCount == 1L

		fun save(state: JumpFreighterCargoOperation) {
			col.updateOne(
				JumpFreighterCargoOperation::shipId eq state.shipId,
				combine(
					setValue(JumpFreighterCargoOperation::owner, state.owner),
					setValue(JumpFreighterCargoOperation::operationType, state.operationType),
					setValue(JumpFreighterCargoOperation::status, state.status),
					setValue(JumpFreighterCargoOperation::processed, state.processed),
					setValue(JumpFreighterCargoOperation::total, state.total),
					setValue(JumpFreighterCargoOperation::startedAtMillis, state.startedAtMillis),
					setValue(JumpFreighterCargoOperation::updatedAtMillis, state.updatedAtMillis),
					setValue(JumpFreighterCargoOperation::slotKeys, state.slotKeys),
					setValue(JumpFreighterCargoOperation::queuedItems, state.queuedItems),
					setValue(JumpFreighterCargoOperation::shipmentId, state.shipmentId),
					setValue(JumpFreighterCargoOperation::destinationTerritory, state.destinationTerritory),
					setValue(JumpFreighterCargoOperation::operationId, state.operationId),
					setValue(JumpFreighterCargoOperation::pendingForfeiture, state.pendingForfeiture),
					setValue(JumpFreighterCargoOperation::unsettledDeliveries, state.unsettledDeliveries),
					setValue(JumpFreighterCargoOperation::loadWorldId, state.loadWorldId),
					setValue(JumpFreighterCargoOperation::loadComputerKey, state.loadComputerKey)
				),
				UpdateOptions().upsert(true)
			)
		}
	}
}
