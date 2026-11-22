package app.ultima.protocol

import kotlinx.serialization.Serializable

/** A persisted-device receipt, never a read receipt. */
@Serializable data class TextReceiptQuery(val ids: List<String>)

@Serializable data class TextReceipt(val id: String, val receivedAt: Long? = null)

@Serializable data class TextReceipts(val receipts: List<TextReceipt>)
