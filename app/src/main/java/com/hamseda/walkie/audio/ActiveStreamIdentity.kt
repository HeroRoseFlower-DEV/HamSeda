package com.hamseda.walkie.audio

/**
 * Identity of the codec (and its companion object: capture callback or
 * jitter buffer) bound to a running capture/playback stream.
 *
 * Starting an already-running stream used to return `true` silently while
 * the worker kept encoding/decoding with the *previous* codec and
 * callback/buffer — a new session could believe its codec was live while
 * audio actually flowed through a stale (possibly closed) one. This
 * tracker makes the start decision explicit:
 *
 * - not running -> [Decision.START_NEW]
 * - running with the same codec instance (and, when [auxMustMatch], the
 *   same companion instance) -> [Decision.ALREADY_RUNNING], idempotent
 * - running with a different codec/companion ->
 *   [Decision.REJECT_DIFFERENT], so the caller fails visibly instead of
 *   silently streaming through the old identity.
 *
 * Capture passes `auxMustMatch = false`: SessionManager creates a fresh
 * callback lambda per PTT press, and the engine swaps the live callback
 * instead of rejecting. Playback passes `true`: a different jitter
 * buffer would strand the worker on the old queue.
 *
 * Pure logic, unit-tested on the JVM; AudioEngine owns the locking.
 */
internal class ActiveStreamIdentity {

    enum class Decision { START_NEW, ALREADY_RUNNING, REJECT_DIFFERENT }

    @Volatile
    var codec: AudioCodec? = null
        private set

    @Volatile
    var aux: Any? = null
        private set

    @Volatile
    var generation: Long = 0L
        private set

    fun decision(
        running: Boolean,
        newCodec: AudioCodec,
        newAux: Any?,
        auxMustMatch: Boolean,
    ): Decision {
        if (!running) return Decision.START_NEW
        val activeCodec = codec ?: return Decision.REJECT_DIFFERENT
        if (activeCodec !== newCodec) return Decision.REJECT_DIFFERENT
        if (auxMustMatch && aux !== newAux) return Decision.REJECT_DIFFERENT
        return Decision.ALREADY_RUNNING
    }

    /** Binds [codec]/[aux] as the identity of worker [generation]. */
    fun bind(codec: AudioCodec, aux: Any?, generation: Long) {
        this.codec = codec
        this.aux = aux
        this.generation = generation
    }

    /** Replaces only the companion object (capture callback swap). */
    fun updateAux(aux: Any?) {
        this.aux = aux
    }

    /**
     * Clears the identity, but only if it still belongs to [generation]
     * (or unconditionally when [generation] is null, e.g. explicit stop):
     * a zombie worker from an older generation must not clear the
     * identity of its replacement.
     */
    fun clear(generation: Long? = null) {
        if (generation != null && generation != this.generation) return
        codec = null
        aux = null
    }
}
