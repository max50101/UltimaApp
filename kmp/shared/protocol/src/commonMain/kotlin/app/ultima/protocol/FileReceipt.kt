package app.ultima.protocol

import kotlinx.serialization.Serializable

/** A recipient's report after local publication, not proof of reading or continued possession. */
@Serializable data class FileSavedReceipt(val sha256: String)

@Serializable data class FileReceipt(val id: String, val savedAt: Long? = null)

@Serializable data class FileReceiptQuery(val ids: List<String>)

@Serializable data class FileReceiptList(val receipts: List<FileReceipt>)
