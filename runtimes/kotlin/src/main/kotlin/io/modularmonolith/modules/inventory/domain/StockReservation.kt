package io.modularmonolith.modules.inventory.domain

import io.modularmonolith.common.domain.Entity
import io.modularmonolith.common.domain.newId
import kotlin.time.Instant
import kotlin.uuid.Uuid

enum class ReservationStatus { Reserved, Committed, Released, Rejected }

/** Where the reserved goods go. A rejected reservation keeps only the recipient. */
data class ShippingAddress(val street: String, val city: String, val country: String, val postalCode: String) {
    companion object {
        val NONE = ShippingAddress("", "", "", "")
    }
}

/** What happened to one order's stock: at most one per order, whether it was reserved or refused. */
class StockReservation(
    val id: Uuid,
    val orderId: Uuid,
    val orderNumber: String,
    val recipientName: String,
    val address: ShippingAddress,
    status: ReservationStatus,
    val rejectionReason: String?,
    val lines: List<ReservedLineSnapshot>,
    val createdAtUtc: Instant,
    updatedAtUtc: Instant,
) : Entity() {
    var status: ReservationStatus = status
        private set
    var updatedAtUtc: Instant = updatedAtUtc
        private set

    fun release(now: Instant): Boolean {
        if (status != ReservationStatus.Reserved) return false
        status = ReservationStatus.Released
        updatedAtUtc = now
        return true
    }

    /**
     * The goods left the warehouse. A released reservation can still be committed: the cancellation reached Inventory
     * before the dispatch did, but the goods are gone all the same.
     */
    fun commit(now: Instant): Boolean {
        if (status != ReservationStatus.Reserved && status != ReservationStatus.Released) return false
        status = ReservationStatus.Committed
        updatedAtUtc = now
        return true
    }

    companion object {
        /** The width of `rejection_reason` here and in Orders. */
        const val MAX_REJECTION_REASON_LENGTH = 1000

        fun reserved(
            orderId: Uuid,
            customerId: Uuid,
            orderNumber: String,
            recipientName: String,
            address: ShippingAddress,
            lines: List<ReservedLineSnapshot>,
            now: Instant,
        ) = StockReservation(
            newId(), orderId, orderNumber, recipientName, address, ReservationStatus.Reserved, null, lines, now, now,
        ).apply {
            raise(
                OrderStockReservedDomainEvent(
                    newId(), now, orderId, customerId, orderNumber, recipientName, address.street, address.city,
                    address.country, address.postalCode, lines,
                ),
            )
        }

        fun rejected(
            orderId: Uuid,
            orderNumber: String,
            recipientName: String,
            shortages: List<String>,
            now: Instant,
        ): StockReservation {
            val reason = describeShortages(shortages)
            return StockReservation(
                newId(), orderId, orderNumber, recipientName, ShippingAddress.NONE, ReservationStatus.Rejected, reason,
                emptyList(), now, now,
            ).apply { raise(OrderStockRejectedDomainEvent(newId(), now, orderId, orderNumber, reason)) }
        }

        /**
         * Joins one sentence per short line. When they do not all fit in [MAX_REJECTION_REASON_LENGTH], keeps as many
         * whole sentences as fit and ends with how many lines were left out.
         */
        fun describeShortages(shortages: List<String>): String {
            val reason = shortages.joinToString(" ")
            if (reason.length <= MAX_REJECTION_REASON_LENGTH) return reason
            val summary = StringBuilder()
            var shown = 0
            while (shown < shortages.size) {
                val next = if (summary.isEmpty()) shortages[shown] else " ${shortages[shown]}"
                val omittedIfStoppedHere = " ${moreLinesShort(shortages.size - shown - 1)}"
                if (summary.length + next.length + omittedIfStoppedHere.length > MAX_REJECTION_REASON_LENGTH) break
                summary.append(next)
                shown++
            }
            val omitted = moreLinesShort(shortages.size - shown)
            return if (summary.isEmpty()) omitted else "$summary $omitted"
        }

        private fun moreLinesShort(count: Int) =
            if (count == 1) "1 more line cannot be reserved." else "$count more lines cannot be reserved."
    }
}
