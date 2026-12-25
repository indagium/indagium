package com.indagium.ui.holiday.play

/**
 * What the sports games share: a match of rounds with its board, the two sides the player can take by pressing the thing they want to play with, and
 * the rounds that come by themselves but only while the player's pointer is there to answer them.
 */
internal abstract class SportGame(protected val play: PlayEngine, hints: List<PlayHint>) {
    protected val match = requireNotNull(play.match)
    protected val board = PlayScoreboard(play, hints)

    /** The player keeps the goal (blocks, pitches) instead of shooting (batting). */
    protected var defending = false
        private set

    /** Raised whenever what was planned for later no longer holds: another side, a new match. */
    private var shift = 0
    private var next: (() -> Unit)? = null
    private var idle = 0.0

    init {
        play.onPlay = { on -> if (on) board.explain() else stop() }
        match.onReset = {
            stop()
            board.show()
        }
        play.tick { dt, _ -> await(dt) }
    }

    /** The pointer is where the player can answer the next round. */
    protected abstract fun ready(): Boolean

    /** Puts the toys in place for the side now taken, and ends whatever is in the air without counting it. */
    protected abstract fun takePlaces()

    protected fun pointerIn(x: ClosedFloatingPointRange<Double>): ToyPoint? = play.pointer?.takeIf { it.x in x && it.y > PLAY_ZONE_TOP }

    /** Changes sides; whether that was a change. */
    protected fun take(defend: Boolean): Boolean {
        if (defending == defend) return false
        defending = defend
        drop()
        board.understood()
        takePlaces()
        return true
    }

    /** Back to where the game waits for the player. */
    protected fun stop() {
        defending = false
        drop()
        takePlaces()
    }

    private fun drop() {
        shift++
        next = null
    }

    /** Runs [run] in [seconds] unless the player has changed sides or stopped by then. */
    protected fun later(seconds: Double, run: () -> Unit) {
        val now = shift
        play.after(seconds) { if (now == shift) run() }
    }

    /** Runs [run] in [seconds], or once the player is there after that; when nobody comes the game stops. */
    protected fun whenReady(seconds: Double, run: () -> Unit) = later(seconds) {
        idle = 0.0
        if (ready()) run() else next = run
    }

    private fun await(dt: Double) {
        val run = next ?: return
        play.stayAwake()
        if (ready()) {
            next = null
            later(BREATH_SEC, run)
        } else {
            idle += dt
            if (idle > PATIENCE_SEC) stop()
        }
    }

    private companion object {
        const val PLAY_ZONE_TOP = 430.0
        const val BREATH_SEC = 0.5
        const val PATIENCE_SEC = 20.0
    }
}
