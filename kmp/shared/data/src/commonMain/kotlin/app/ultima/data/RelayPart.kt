package app.ultima.data

import app.ultima.protocol.TerminalFrame

/**
 * The frames waiting for the stream of the current connection. Handed to a [RelayPart] for as
 * long as that connection lasts.
 */
interface RelayLine {
    /**
     * For frames that must arrive, such as offering and withdrawing something: they go ahead of
     * everything else and are never dropped.
     */
    fun control(frame: TerminalFrame)

    /**
     * For frames that are worth nothing late, such as a picture: false when the line is full and
     * the frame was dropped, so the sender can tell and make up for it.
     */
    fun offer(frame: TerminalFrame): Boolean

    /**
     * For a binary frame (video), behind every text frame: false when the line is full and the
     * frame was dropped. Whoever dropped one frame of a video must go on from a key frame.
     */
    fun offerBinary(bytes: ByteArray): Boolean
}

/**
 * Another feature on this device's one stream to the server (ADR-039). The server replaces an
 * older stream of the same device with a newer one, so a device can only ever have one; a feature
 * that needs the stream takes part in the one terminal sharing keeps, through this.
 */
interface RelayPart {
    /**
     * The newest protocol this part can use. The stream is asked for the newest any part names; a
     * server that does not know it gives an older one, and [serve] is told which was agreed.
     */
    val protocol: Int
        get() = 1

    /**
     * Called when a stream has opened, with the protocol agreed for it, and cancelled when that
     * stream ends. Whatever the part offered on an earlier stream is unknown to this one and has
     * to be offered again.
     */
    suspend fun serve(protocol: Int, line: RelayLine)

    /**
     * Every frame that arrives, after terminal sharing has dealt with it. Called in the order the
     * frames arrive; a part ignores the kinds that are not its own and must not hold the stream up.
     */
    suspend fun received(frame: TerminalFrame)

    /** A binary frame that arrived. Called in order, apart from the text frames. */
    suspend fun receivedBinary(bytes: ByteArray) {}
}
